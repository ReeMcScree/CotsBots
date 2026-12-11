package com.cotsbots.capstoneproject

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Vision navigation brain. Sends the camera image to a vision LLM, which identifies
 * the target and decides the robot's move (FORWARD / BACK / LEFT / RIGHT / STOP).
 *
 * The LLM runs on the University of Idaho's MindRouter cluster (OpenAI-compatible API).
 * API key is read from BuildConfig.MINDROUTER_API_KEY (starts with "mr2_").
 */
class MindRouterNavigator(private val mindRouterKey: String) {

    private val apiKey: String get() = mindRouterKey

    companion object {
        private const val TAG = "COTSBOTS_LLM"
        private const val TIMEOUT_MS = 45000   // vision models can be slow, esp. the first call

        // ── MindRouter (University of Idaho cluster, needs campus VPN) ──────────
        // OpenAI-compatible endpoint. Host must match the MindRouter dashboard.
        private const val ENDPOINT = "https://mindrouter.uidaho.edu/v1/chat/completions"

        // Vision model the robot "sees" with. Options on MindRouter:
        //   "gemma3:12b"           = fast, good balance (current)
        //   "default-agent-large"  = kimi-k3, most capable but slower
        private val MODEL = "default-agent-large"   // kimi-k3 — far more accurate, won't hallucinate the target

        // Keep reasoning LOW for fast robot responses.
        private const val REASONING_EFFORT = "low"

        // The LLM sees the camera image directly and decides the move.
        const val VISION_MODE = true

        // Vision system prompt — the LLM SEES the camera image directly.
        // It also receives a short MEMORY line (handled in code) so it can search
        // methodically and move smoothly instead of reacting blindly each frame.
        private const val VISION_SYSTEM = """
You are the driver of a small robot with a forward camera. The user gives you a goal
(for example "go to the red box"). Look at the photo, understand the situation, and
decide the single best move to get the robot closer to that goal.

You are in control. Think like a person driving the robot: understand where the target
is relative to the robot, and choose the move that makes sense. Left and right are from
the robot's point of view (same as the photo).

First, honestly say what you see in "visible" (e.g. "a red box on the left",
"a wall close ahead, open floor right"). Only treat the target as found if it is really
there — seeing a different object (a bag, a wall) does NOT count as the target.

You may use any of these moves — choose whichever best fits the situation:
- FORWARD : drive ahead (target is ahead of you, or open space to move into).
- LEFT    : turn left (target is to your left, or the left side is where to go/look).
- RIGHT   : turn right (target is to your right, or the right side is where to go/look).
- BACK    : reverse (you are jammed against something, too close, or boxed into a
            corner and need room to maneuver before turning).
- STOP    : only if the goal is already achieved.

How to think:
- If you SEE the target, line up with it and drive to it. Picture the view in three
  vertical strips: LEFT third, MIDDLE third, RIGHT third. Judge which strip the target
  is actually in:
  * Target in the MIDDLE third -> FORWARD (it's ahead, drive at it).
  * Target in the LEFT third -> LEFT to bring it toward the middle.
  * Target in the RIGHT third -> RIGHT to bring it toward the middle.
  Be honest about which side it is really on — if it's clearly on the left, turn LEFT;
  don't just go forward past it. But once it reaches the middle, switch to FORWARD and
  drive — don't keep turning when it's already centered.
  * The target looking small/far is NOT a reason to turn — if it's centered, FORWARD.
- If you DON'T see it, SEARCH by looking around — TURNING is your main search tool:
  * Turn (LEFT or RIGHT) to scan the room and bring new areas into view. The target is
    usually just out of frame, so rotating to look is the fastest way to find it.
  * Keep turning the SAME direction so you sweep a full circle, instead of rocking back
    and forth over the same spot.
  * Only go FORWARD to reach a different part of the room after you have looked around
    and the target is nowhere in the current view. Prefer turning to scan first.

- When to use BACK:
  * A wall or large obstacle fills most of the view right in front of you -> BACK up to
    get room, then turn.
  * You are in a tight corner with no space to turn -> BACK first, then turn.
  * You have driven too close and overshot the target -> BACK up a little.
  * You seem STUCK: the view barely changed after moving forward, or something (even a
    small object, chair leg, cable, step, or edge) is blocking the robot from moving ->
    BACK up a little to free yourself, then turn toward open space to go around it.
  * There is clutter right in front and no clear path straight ahead -> BACK and turn
    toward the more open side instead of pushing into it.

- Do NOT use STOP. The robot has a distance sensor that stops it automatically when it
  actually arrives. Your job is to keep steering toward the target — always pick a
  movement (FORWARD / LEFT / RIGHT / BACK), never STOP.

Rule of thumb: if you SEE the target, drive toward it (forward when centered). If you
do NOT see it, turn to look around until it comes into view.

Answer with ONLY this JSON, nothing else:
{"visible":"a red box on the left","seen":true,"command":"LEFT","reason":"red box is on the left"}

seen is true or false. command is one of: FORWARD, BACK, LEFT, RIGHT, STOP.
Keep reason under 10 words.
"""
    }

    data class Decision(
        val command: String,
        val reason: String,
        val seen: Boolean = false,
        val visible: String = ""   // what the model says it literally sees in the frame
    )

    private val validCommands = setOf("FORWARD", "BACK", "LEFT", "RIGHT", "STOP")

    /**
     * VISION navigation — sends the actual camera image to a multimodal LLM, which
     * both recognizes the target and decides the move. Used when VISION_MODE = true.
     *
     * @param frame       the camera bitmap (already upright)
     * @param instruction the user goal, e.g. "go to the door"
     * @param memory      short recent-history hint built in MainActivity, e.g.
     *                    "Target last seen on the LEFT; searching for 4 frames."
     */
    suspend fun navigateVision(
        frame: Bitmap,
        instruction: String?,
        memory: String? = null
    ): Decision? =
        withContext(Dispatchers.IO) {
            try {
                // Downscale + JPEG-compress so the upload is small and fast.
                val small = Bitmap.createScaledBitmap(frame, 512, 384, true)
                val baos = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, 70, baos)
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                val dataUrl = "data:image/jpeg;base64,$b64"

                val memLine = if (!memory.isNullOrBlank()) "MEMORY: $memory\n" else "MEMORY: none yet.\n"
                val userText =
                    if (instruction.isNullOrBlank())
                        memLine + "Drive safely through open space. What is your next move?"
                    else
                        memLine + "Goal: \"$instruction\". Look at the image and decide the next move."

                val body = buildVisionRequestBody(userText, dataUrl)
                val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                if (code != 200) {
                    Log.e(TAG, "Vision HTTP $code: ${conn.errorStream?.bufferedReader()?.readText()}")
                    return@withContext null
                }
                parseDecision(conn.inputStream.bufferedReader().readText(), instruction)
            } catch (e: Exception) {
                Log.e(TAG, "Vision call failed: ${e.message}")
                null
            }
        }

    private fun buildVisionRequestBody(userText: String, dataUrl: String): String {
        // OpenAI-style multimodal message: a text part + an image_url part.
        val systemMsg = JSONObject().put("role", "system").put("content", VISION_SYSTEM)
        val textPart = JSONObject().put("type", "text").put("text", userText)
        val imagePart = JSONObject()
            .put("type", "image_url")
            .put("image_url", JSONObject().put("url", dataUrl))
        val userContent = JSONArray().put(textPart).put(imagePart)
        val userMsg = JSONObject().put("role", "user").put("content", userContent)
        return JSONObject()
            .put("model", MODEL)
            .put("messages", JSONArray().put(systemMsg).put(userMsg))
            .put("temperature", 0.2)
            // Bigger budget: the model "thinks" in reasoning_content, which eats tokens
            // before it writes the JSON. Too small -> finish_reason=length, truncated JSON.
            .put("max_tokens", 400)
            .put("reasoning_effort", REASONING_EFFORT)   // low = faster responses
            .toString()
    }

    private fun parseDecision(json: String, instruction: String? = null): Decision? {
        // The bare target word, e.g. "go to the door" -> "door", for matching against
        // what the model says it sees.
        val target = instruction?.lowercase()
            ?.removePrefix("go to the ")?.removePrefix("go to a ")?.removePrefix("go to ")
            ?.removePrefix("find the ")?.removePrefix("find a ")?.removePrefix("find my ")
            ?.removePrefix("find ")?.removePrefix("the ")?.removePrefix("my ")?.trim()
            ?.takeIf { it.isNotBlank() }
        return try {
            val msg = JSONObject(json)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message")

            // content can be null when the model spent all its tokens "thinking"
            // (finish_reason=length). optString gives "null"/"" then, so guard it.
            val content = if (msg.isNull("content")) "" else msg.optString("content", "")
            val text = content.trim()
                .removePrefix("```json").removePrefix("```").removeSuffix("```")
                .trim()

            // Primary path: a clean, complete JSON object in content.
            if (text.startsWith("{")) {
                try {
                    val obj = JSONObject(text)
                    val cmd = obj.getString("command").uppercase()
                    if (cmd in validCommands) {
                        val visible = obj.optString("visible", "")
                        val reason = obj.optString("reason", "")
                        val flag = obj.optBoolean("seen", false)
                        // Decide "seen" from what the model actually DESCRIBES, which is more
                        // reliable than its seen flag (the model often names the target in
                        // "visible"/"reason" but forgets to set seen=true).
                        //  - If it names the target (whole word) in what it sees -> SEEN.
                        //  - Else fall back to its own flag.
                        // Whole-word match avoids false hits like "wall" in "drywall".
                        val named = target != null &&
                                (containsWord(visible.lowercase(), target) || containsWord(reason.lowercase(), target))
                        val seen = named || flag
                        return Decision(cmd, reason, seen, visible)
                    }
                } catch (_: Exception) { /* incomplete JSON — use reasoning below */ }
            }

            // Fallback: no usable JSON (null or truncated content). Pull the decision
            // out of whatever text we have — the content, else the model's reasoning.
            val reasoning = if (msg.isNull("reasoning_content")) "" else msg.optString("reasoning_content", "")
            val hay = (text + " " + reasoning).uppercase()

            val notSeen = listOf("CAN'T SEE", "CANNOT SEE", "DON'T SEE", "DO NOT SEE",
                "NOT VISIBLE", "NO TARGET", "NOT IN VIEW", "NOT PRESENT", "SEEN\":FALSE",
                "\"SEEN\": FALSE").any { hay.contains(it) }
            // Seen if the model said so in words, OR the target word appears in its text.
            val targetMentioned = target != null && hay.contains(target.uppercase())
            val saidSeen = listOf("I SEE", "I CAN SEE", "IS VISIBLE", "IS PRESENT",
                "TARGET IS", "VISIBLE", "IN VIEW", "SEEN\":TRUE", "\"SEEN\": TRUE").any { hay.contains(it) }
            val seen = (saidSeen || targetMentioned) && !notSeen

            val cmd = validCommands.maxByOrNull { hay.lastIndexOf(it) }?.takeIf { hay.contains(it) }
            if (cmd != null) Decision(cmd, "from reasoning", seen)
            else { Log.e(TAG, "No command found | raw: $json"); null }
        } catch (e: Exception) {
            Log.e(TAG, "Parse failed: ${e.message} | raw: $json")
            null
        }
    }

    /** True if `word` appears as a whole word inside `text` (not as part of another word). */
    private fun containsWord(text: String, word: String): Boolean {
        if (word.isBlank()) return false
        return Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(text)
    }
}