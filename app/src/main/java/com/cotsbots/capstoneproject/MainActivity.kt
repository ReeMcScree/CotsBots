package com.cotsbots.capstoneproject

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import org.opencv.android.OpenCVLoader
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "COTSBOTS"
        private const val AUTO_INTERVAL_MS = 300L    // pause between decisions (0.3s = as fast as the LLM allows)
        // Each move runs a little SHORTER than the decision interval, so the robot
        // finishes the step and briefly settles before the next decision. This stops
        // it "running past" its own thinking and jittering between directions.
        private const val MOVE_MS = 700              // forward step length (fast travel is fine)
        // Turns are SMALL nudges now: short + slower, so the camera doesn't sweep past
        // the target between frames. Robot turns a little, looks, turns a little more.
        // Max speed on everything. Turn burst kept short so it still doesn't overshoot.
        private const val TURN_MS = 200              // keep short so it doesn't sweep past the target
        private const val MOTOR_FWD = 255            // forward speed (max)
        private const val MOTOR_TURN = 255           // turn speed (max)
    }

    private lateinit var ble: RobotBleManager
    private val annotator = ObstacleAnnotator()
    private lateinit var navigator: MindRouterNavigator

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val latestFrame = AtomicReference<Bitmap?>(null)
    // Latest OpenCV result, produced once by the camera thread and reused by the
    // nav loop — so process() is NOT run twice on two threads at once.
    private val latestResult = AtomicReference<ObstacleAnnotator.Result?>(null)

    // Compose state
    private val btStatus = mutableStateOf("BT: —")
    private val navRunning = mutableStateOf(false)
    private val annotatedView = mutableStateOf<Bitmap?>(null)      // what the robot "sees"
    private val chatLog = mutableStateListOf<ChatLine>()           // conversation
    private val busy = mutableStateOf(false)                       // a request is in flight

    private var navJob: Job? = null

    // Decision smoothing — stops one noisy frame from sending the robot in a random
    // direction. We only ACT on a command once the LLM has said it twice in a row.
    private var lastCommand: String = ""     // the command we last actually sent
    private var pendingCommand: String = ""  // a new command waiting for confirmation

    // ── Vision-search memory ─────────────────────────────────────────────────
    // Gives the LLM a short history so it searches methodically instead of blindly.
    private var lastSeenSide: String = ""    // "LEFT"/"RIGHT"/"CENTER" where target last appeared
    private var searchFrames: Int = 0        // how many frames in a row with no target found
    private var turnStreak: Int = 0          // consecutive turns while searching (breaks spinning)
    private var stuckCount: Int = 0          // forward moves with no view change = physically stuck
    private var sweepSteps: Int = 0          // turn steps taken in the current 360 search sweep
    private val SWEEP_FULL = 12              // RIGHT turns that make ~one full circle (tune per robot)
    private var framesSinceSeen: Int = 99    // frames since the target was last seen
    private val RE_ACQUIRE = 3               // if lost within this many frames, turn back to re-find it

    // ── Skip redundant LLM calls when the view hasn't changed ─────────────────
    // A tiny "fingerprint" of the last frame we sent; if the new frame is almost
    // identical, we reuse the last decision instead of wasting an LLM call.
    private var lastFingerprint: IntArray? = null
    private var lastDecision: MindRouterNavigator.Decision? = null

    /** Cheap 8x8 grayscale fingerprint of a bitmap for same-frame detection. */
    private fun fingerprint(bmp: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(bmp, 8, 8, true)
        val fp = IntArray(64)
        for (y in 0 until 8) for (x in 0 until 8) {
            val p = small.getPixel(x, y)
            fp[y * 8 + x] = (((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3)
        }
        return fp
    }

    /** How different two fingerprints are (sum of absolute brightness diffs). */
    private fun frameDiff(a: IntArray, b: IntArray): Int {
        var d = 0; for (i in a.indices) d += kotlin.math.abs(a[i] - b[i]); return d
    }

    data class ChatLine(val from: String, val text: String)

    private val permissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.ACCESS_FINE_LOCATION
    )
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startEverything() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (!OpenCVLoader.initLocal()) {
            Toast.makeText(this, "OpenCV failed to load", Toast.LENGTH_LONG).show()
        }
        ble = RobotBleManager(this)
        ble.onStatus = { s -> runOnUiThread { btStatus.value = s } }
        navigator = MindRouterNavigator(BuildConfig.MINDROUTER_API_KEY)

        setContent { MaterialTheme(colorScheme = darkColorScheme()) { Screen() } }

        if (permissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED })
            startEverything()
        else permLauncher.launch(permissions)
    }

    private fun startEverything() {
        ble.startScan()
        bindCamera()
    }

    // ── One camera analysis loop: always annotate for the live view ───────────

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setTargetRotation(windowManager.defaultDisplay.rotation)
                .build().also {
                    it.setAnalyzer(cameraExecutor) { proxy ->
                        val bmp = proxy.toBitmap()
                        proxy.close()
                        if (bmp != null) {
                            latestFrame.set(bmp)
                            // Process ONCE here; the nav loop reuses this result.
                            try {
                                val r = annotator.process(bmp)
                                latestResult.set(r)
                                annotatedView.value = r.annotated
                            } catch (e: Exception) {
                                Log.e(TAG, "annotate: ${e.message}")
                            }
                        }
                    }
                }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            } catch (e: Exception) { Log.e(TAG, "camera: ${e.message}") }
        }, ContextCompat.getMainExecutor(this))
    }

    // The current goal: null = autonomous (no instruction), else the user's text.
    @Volatile private var activeInstruction: String? = null

    // ── Chat: typed instruction becomes an ongoing goal; the loop keeps acting ─

    private fun sendChat(instruction: String) {
        chatLog.add(ChatLine("You", instruction))

        // MOTION COMMAND? If the text is a movement instruction (circle, spin, forward,
        // turn left...), perform that motion directly instead of vision-searching.
        if (tryMotionCommand(instruction)) return

        activeInstruction = instruction
        // Start the navigation loop if it isn't already running.
        if (!navRunning.value) {
            startNavLoop()
        } else {
            chatLog.add(ChatLine("Robot", "New goal: $instruction"))
        }
    }

    /**
     * Recognize simple movement commands and run them directly (no camera/LLM).
     * Returns true if the text was a motion command and was handled.
     */
    private fun tryMotionCommand(text: String): Boolean {
        val t = text.lowercase().trim()
        // Build a sequence of step words to run. Each word = one wordToCommand() move.
        val steps: List<String> = when {
            // Circle / loop = repeat (small RIGHT turn, then FORWARD) so it arcs around.
            t.contains("circle") || t.contains("loop") ->
                (1..10).flatMap { listOf("RIGHT", "FORWARD") }
            // Spin in place = just keep turning.
            t.contains("spin") || t.contains("rotate") || t.contains("turn around") ->
                List(10) { "RIGHT" }
            // Square = forward, forward, turn 90-ish, x4.
            t.contains("square") ->
                (1..4).flatMap { listOf("FORWARD", "FORWARD", "RIGHT", "RIGHT", "RIGHT") }
            t == "forward" || t.contains("go forward") || t.contains("go straight") || t.contains("move forward") ->
                listOf("FORWARD", "FORWARD", "FORWARD")
            t == "back" || t.contains("go back") || t.contains("reverse") || t.contains("backward") ->
                listOf("BACK", "BACK", "BACK")
            t.contains("turn left") || t == "left" ->
                listOf("LEFT", "LEFT")
            t.contains("turn right") || t == "right" ->
                listOf("RIGHT", "RIGHT")
            t == "stop" || t.contains("halt") ->
                listOf("STOP")
            else -> null
        } ?: return false

        // Stop the vision loop so it doesn't fight the motion.
        if (navRunning.value) { navRunning.value = false; navJob?.cancel(); navJob = null }
        activeInstruction = null

        chatLog.add(ChatLine("Robot", "Motion: $text"))
        lifecycleScope.launch {
            for (step in steps) {
                val motors = if (step == "STOP") "0,0,0" else wordToCommand(step)
                ble.sendCommand(motors)
                withContext(Dispatchers.Main) {
                    chatLog.add(ChatLine("Motors", "$step → $motors"))
                }
                delay(400)   // let each step run before the next
            }
            ble.sendCommand("0,0,0")
            withContext(Dispatchers.Main) { chatLog.add(ChatLine("Robot", "Motion done")) }
        }
        return true
    }

    // ── Button: toggle the loop on/off (autonomous, no instruction) ───────────

    private fun toggleAuto() {
        if (navRunning.value) {
            navRunning.value = false
            navJob?.cancel(); navJob = null
            activeInstruction = null
            ble.sendCommand("0,0,0")
            clearMemory()                        // wipe all stale state when stopping
            chatLog.add(ChatLine("Robot", "Navigation OFF — memory cleared"))
            return
        }
        activeInstruction = null   // button = autonomous
        startNavLoop()
    }

    /** Strip command words so a goal reads as just the object: "go to the chair" -> "chair". */
    private fun cleanGoal(g: String?): String {
        if (g.isNullOrBlank()) return "the target"
        var s = g.trim()
        for (p in listOf("go to the ", "go to a ", "go to ", "find the ", "find a ",
            "find my ", "find ", "move to the ", "move to ", "get to the ",
            "get to ", "drive to the ", "drive to ", "the ", "a ", "my ")) {
            if (s.startsWith(p, ignoreCase = true)) { s = s.substring(p.length); break }
        }
        return s.trim().ifBlank { g.trim() }
    }

    /** Clear all navigation memory/caches so the next run starts completely fresh. */
    private fun clearMemory() {
        lastCommand = ""; pendingCommand = ""
        lastSeenSide = ""; searchFrames = 0; turnStreak = 0; stuckCount = 0; sweepSteps = 0; framesSinceSeen = 99
        lastFingerprint = null; lastDecision = null
    }

    // ── The single continuous navigation loop (used by both chat and button) ──

    private fun startNavLoop() {
        if (navRunning.value) return
        navRunning.value = true
        lastCommand = ""; pendingCommand = ""   // fresh start, no stale direction
        lastSeenSide = ""; searchFrames = 0; turnStreak = 0; stuckCount = 0; sweepSteps = 0; framesSinceSeen = 99  // clear search memory for the new goal
        lastFingerprint = null; lastDecision = null  // clear same-frame cache
        chatLog.add(ChatLine("Robot",
            if (activeInstruction != null) "Navigating: $activeInstruction" else "Auto navigation ON"))
        navJob = lifecycleScope.launch(Dispatchers.Default) {
            while (isActive && navRunning.value) {
                val frame = latestFrame.get()
                val r = latestResult.get()
                if (frame == null || r == null) { delay(200); continue }

                // Local safety override — stop immediately if something is close.
                if (r.danger) {
                    ble.sendCommand("0,0,0")
                    withContext(Dispatchers.Main) { chatLog.add(ChatLine("Robot", "STOP — obstacle close")) }
                    delay(500); continue
                }

                val goal = activeInstruction

                // ── VISION MODE: the LLM SEES the camera image and decides directly.
                // No YOLO, no OpenCV text — one multimodal call does identify + move.
                if (MindRouterNavigator.VISION_MODE) {
                    // ── Skip the LLM only when IDLE (no active goal) and the view hasn't
                    // changed. While chasing a target we must re-check every frame — otherwise
                    // the robot keeps repeating "FORWARD" and drives past the target. ──
                    val fp = fingerprint(frame)
                    val prev = lastFingerprint
                    val SAME_FRAME_THRESHOLD = 120
                    if (goal.isNullOrBlank() && prev != null && lastDecision != null &&
                        frameDiff(fp, prev) < SAME_FRAME_THRESHOLD) {
                        withContext(Dispatchers.Main) {
                            lastDecision?.let { ble.sendCommand(wordToCommand(it.command)) }
                            chatLog.add(ChatLine("Thinking", "same view — reusing last decision (saved a call)"))
                        }
                        delay(AUTO_INTERVAL_MS)
                        continue
                    }
                    lastFingerprint = fp   // remember this frame for next comparison

                    // Memory is only a SEARCH HINT for when the target is not visible.
                    // It must NOT tell the model the target is present — the model decides
                    // that from the actual photo each frame.
                    val memory = buildString {
                        if (searchFrames > 0) {
                            if (lastSeenSide.isNotEmpty())
                                append("Hint: while searching, the target was last toward the $lastSeenSide. ")
                            append("Still looking (${searchFrames} frames). Judge the target only from the photo.")
                        } else {
                            append("Judge the target only from the current photo.")
                        }
                    }

                    var decision = navigator.navigateVision(frame, goal, memory)

                    // Don't let it STOP when it hasn't actually found the target.
                    if (decision != null && !decision.seen && goal != null && decision.command == "STOP") {
                        decision = MindRouterNavigator.Decision("RIGHT", "searching — scanning", false)
                    }

                    // Track how long since we last saw the target, and which side it was on.
                    if (decision != null && decision.seen) {
                        framesSinceSeen = 0
                        sweepSteps = 0
                        // remember the side from the command it chose toward the target
                        if (decision.command == "LEFT") lastSeenSide = "LEFT"
                        else if (decision.command == "RIGHT") lastSeenSide = "RIGHT"
                    } else {
                        framesSinceSeen++
                    }

                    if (decision != null && goal != null && !decision.seen) {
                        if (framesSinceSeen <= RE_ACQUIRE && lastSeenSide.isNotEmpty()) {
                            // We saw the target VERY recently and just lost it — turn BACK
                            // toward the side it was on to re-acquire it, don't sweep away.
                            decision = MindRouterNavigator.Decision(lastSeenSide, "re-finding target ($lastSeenSide)", false)
                        } else if (sweepSteps < SWEEP_FULL) {
                            // Genuinely lost -> rotate a full circle to check all directions,
                            // including behind the robot, before driving off.
                            decision = MindRouterNavigator.Decision("RIGHT", "scanning around (${sweepSteps + 1}/$SWEEP_FULL)", false)
                            sweepSteps++
                        } else {
                            decision = MindRouterNavigator.Decision("FORWARD", "nothing here — moving to look elsewhere", false)
                            sweepSteps = 0
                        }
                    }

                    // Never trust the LLM's STOP by itself (it hallucinates "reached" when
                    // the target is actually far). STOP is decided ONLY by the OpenCV close
                    // reading below, so turn any model STOP into FORWARD toward the target.
                    if (decision != null && goal != null && decision.command == "STOP") {
                        decision = MindRouterNavigator.Decision("FORWARD", "approaching — not close yet", decision.seen)
                    }

                    // ANTI-SPIN. The model tends to keep turning toward an object instead of
                    // driving to it. Count turns in a row and force a FORWARD step to break it.
                    if (decision != null && goal != null &&
                        (decision.command == "LEFT" || decision.command == "RIGHT")) {
                        turnStreak++
                        // Target IS seen but it keeps turning -> after 3 turns, drive at it.
                        // Target NOT seen (searching) -> let it turn more to scan the room
                        // (a fuller sweep) before forcing a forward exploration step.
                        val limit = if (decision.seen) 3 else 8
                        if (turnStreak >= limit) {
                            val why = if (decision.seen) "approaching target" else "exploring to find target"
                            decision = MindRouterNavigator.Decision("FORWARD", why, decision.seen)
                            turnStreak = 0
                        }
                    } else {
                        turnStreak = 0                   // reset when it drives forward / stops
                    }

                    // STUCK DETECTOR: if we just drove FORWARD but the camera view barely
                    // changed, the robot is physically blocked (a small obstacle, chair leg,
                    // cable, step) even if it doesn't look like a wall. Back up and turn to
                    // go around it. Uses the frame fingerprint (same one used for skip).
                    // Only count as "stuck" if we drove FORWARD, the view barely changed, AND
                    // there is actually something ahead (mid/close not empty). In open space
                    // the view can look similar without being blocked, so require real clutter.
                    val fpNow = fingerprint(frame)
                    val somethingAhead = r.midEdges > 300 || r.closeEdges > 300
                    if (decision != null && lastCommand == "FORWARD" && lastFingerprint != null &&
                        somethingAhead && frameDiff(fpNow, lastFingerprint!!) < 60) {
                        stuckCount++
                        if (stuckCount >= 3) {           // confirmed stuck over 3 forward moves
                            decision = MindRouterNavigator.Decision("BACK", "stuck — backing up to go around", decision.seen)
                            stuckCount = 0
                        }
                    } else {
                        stuckCount = 0
                    }

                    // DISTANCE from OpenCV's CLOSE zone (NOT the LLM) decides when we've
                    // arrived. closeEdges = how much "stuff" is right in front of the robot.
                    //   closeEdges > TOO_CLOSE          -> too near, BACK up a bit.
                    //   closeEdges > ARRIVE_CLOSE       -> close enough, STOP (reached).
                    //   target seen but edges near zero -> jammed against a flat surface -> BACK.
                    // TUNE these to your robot: drive right up to an object, read the on-screen
                    // CLOSE number at the distance you want it to stop, set ARRIVE_CLOSE to it.
                    val ARRIVE_CLOSE = 5000   // raised — your room's background clutter was tripping
                    // 2500 while the target was still far. TUNE with the
                    // COTSBOTS_DIST log: drive right up to an object, read
                    // closeEdges at that point, set this just below it.
                    val TOO_CLOSE    = 7000   // nearer than this = back off
                    val JAMMED       = 30     // near-zero edges while target seen = against it
                    // Log the CLOSE reading each cycle so you can see/tune the real numbers.
                    android.util.Log.d("COTSBOTS_DIST", "closeEdges=${r.closeEdges} mid=${r.midEdges}")

                    // NOTE: removed the "near-zero edges = jammed" rule — an OPEN, empty
                    // scene (plain floor, nothing ahead) looks identical to being jammed,
                    // so it caused false back-ups. Only a genuinely HIGH close reading now
                    // counts as too-close.
                    if (decision != null && decision.seen && goal != null &&
                        r.closeEdges > TOO_CLOSE) {
                        decision = MindRouterNavigator.Decision("BACK", "too close — backing up", true)
                    } else if (decision != null && decision.seen && goal != null &&
                        r.closeEdges > ARRIVE_CLOSE) {   // stop when close, whatever the move was
                        decision = MindRouterNavigator.Decision("STOP", "reached $goal", true)
                    }
                    lastDecision = decision   // remember for same-frame reuse

                    // Trust the model's explicit "seen" flag (true only when it really
                    // sees the target) instead of guessing from the wording.
                    val targetInView = decision != null && decision.seen && decision.command != "STOP"
                    if (targetInView) {
                        // remember which way the target is, reset the search counter
                        lastSeenSide = when (decision!!.command) {
                            "LEFT" -> "LEFT"; "RIGHT" -> "RIGHT"; else -> "CENTER"
                        }
                        searchFrames = 0
                    } else if (decision != null && decision.command != "STOP") {
                        searchFrames++   // still hunting
                    }

                    withContext(Dispatchers.Main) {
                        // Show what the model literally reports seeing, so you can
                        // verify it's being honest (not hallucinating the target).
                        decision?.visible?.takeIf { it.isNotBlank() }?.let {
                            chatLog.add(ChatLine("Sees", it))
                        }
                        // Thought line derived from the FINAL decision's own reason, so it
                        // always matches what the robot actually does (no stale "found it").
                        // The reason text already says scanning / re-finding / approaching.
                        val r2 = decision?.reason ?: ""
                        val targetName = cleanGoal(goal)   // "go to the glass wall" -> "glass wall"
                        val thinking = when {
                            goal.isNullOrBlank() -> "exploring open space"
                            r2.contains("scan", true) || r2.contains("re-find", true) ||
                                    r2.contains("nothing", true) || r2.contains("no ", true) ->
                                "can't see $targetName — searching"
                            else -> "heading to $targetName"
                        }
                        chatLog.add(ChatLine("Thinking", thinking))

                        if (decision == null) {
                            ble.sendCommand("0,0,0")
                            chatLog.add(ChatLine("Robot", "STOP — no response"))
                            lastCommand = "STOP"; pendingCommand = ""
                        } else {
                            val cmd = decision.command
                            // ACT on every decision — no more "checking" that stalls movement.
                            // Only guard against the one harmful jitter: an immediate LEFT<->RIGHT
                            // flip (e.g. LEFT last frame, RIGHT now). In that single case, go
                            // FORWARD instead of rocking in place.
                            val isFlip = (cmd == "LEFT" && lastCommand == "RIGHT") ||
                                    (cmd == "RIGHT" && lastCommand == "LEFT")
                            val finalCmd = if (isFlip) "FORWARD" else cmd
                            if (finalCmd == "STOP") {
                                ble.sendCommand("0,0,0")
                                chatLog.add(ChatLine("Robot", "STOP — ${decision.reason}"))
                                searchFrames = 0
                            } else {
                                val motors = wordToCommand(finalCmd)
                                ble.sendCommand(motors)
                                val why = if (isFlip) "steadying — forward" else decision.reason
                                chatLog.add(ChatLine("Robot", "$finalCmd — $why"))
                                chatLog.add(ChatLine("Motors", "sent → $motors  (left,right,ms)"))
                            }
                            lastCommand = finalCmd
                        }
                    }
                    delay(AUTO_INTERVAL_MS)
                    continue
                }
            }
        }
    }

    private fun wordToCommand(word: String): String {
        // Short, gentle steps. Turns are small nudges, not full spins.
        // NOTE: LEFT/RIGHT motor values are swapped from the "textbook" version because
        // on this robot the motors are wired so the plain version turned the wrong way.
        // If a turn ever goes the wrong direction again, swap these two lines back.
        return when (word) {
            "FORWARD" -> "$MOTOR_FWD,$MOTOR_FWD,$MOVE_MS"
            "BACK"    -> "${-MOTOR_FWD},${-MOTOR_FWD},$MOVE_MS"
            "LEFT"    -> "$MOTOR_TURN,${-MOTOR_TURN},$TURN_MS"   // swapped to match this robot
            "RIGHT"   -> "${-MOTOR_TURN},$MOTOR_TURN,$TURN_MS"   // swapped to match this robot
            else      -> "0,0,0"
        }
    }

    private fun ImageProxy.toBitmap(): Bitmap? = try {
        val y = planes[0].buffer; val u = planes[1].buffer; val v = planes[2].buffer
        val ys = y.remaining(); val us = u.remaining(); val vs = v.remaining()
        val nv21 = ByteArray(ys + us + vs)
        y.get(nv21, 0, ys); v.get(nv21, ys, vs); u.get(nv21, ys + vs, us)
        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, width, height), 80, out)
        val b = out.toByteArray()
        // No rotation here — ObstacleAnnotator rotates the frame upright instead,
        // so both the displayed view and the processing use the same orientation.
        BitmapFactory.decodeByteArray(b, 0, b.size)
    } catch (e: Exception) { Log.e(TAG, "toBitmap: ${e.message}"); null }

    override fun onDestroy() {
        super.onDestroy()
        navRunning.value = false
        navJob?.cancel()
        cameraExecutor.shutdown()
        ble.disconnect()
    }

    // ── UI: annotated view on top, chat below ─────────────────────────────────

    @Composable
    private fun Screen() {
        val orange = Color(0xFFFF6B35)
        var input by remember { mutableStateOf("") }
        val listState = rememberLazyListState()

        LaunchedEffect(chatLog.size) {
            if (chatLog.isNotEmpty()) listState.animateScrollToItem(chatLog.size - 1)
        }

        Scaffold(containerColor = Color(0xFF0A0A0F)) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).padding(10.dp)
            ) {
                // Header
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("🤖 COTSBOTS", color = orange, fontSize = 17.sp,
                        fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f))
                    Text(btStatus.value, color = Color.White, fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace)
                }
                Spacer(Modifier.height(6.dp))

                // Robot vision (annotated OpenCV frame)
                Box(
                    Modifier.fillMaxWidth().weight(1f).background(Color(0xFF111118)),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = annotatedView.value
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "robot vision",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text("Starting camera…", color = Color.Gray,
                            fontFamily = FontFamily.Monospace)
                    }
                }

                Spacer(Modifier.height(6.dp))

                // Controls row
                Row(Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { ble.reconnect() },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3355AA)),
                        shape = RoundedCornerShape(8.dp)
                    ) { Text("RECONNECT", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { toggleAuto() },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (navRunning.value) Color(0xFFAA3333) else orange
                        ),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(if (navRunning.value) "STOP AUTO" else "AUTO NAV",
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                            fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            clearMemory()
                            chatLog.clear()
                            chatLog.add(ChatLine("Robot", "Cleared — fresh start"))
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF555555)),
                        shape = RoundedCornerShape(8.dp)
                    ) { Text("CLEAR", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                }

                Spacer(Modifier.height(6.dp))

                // Chat log
                Box(
                    Modifier.fillMaxWidth().weight(0.9f)
                        .background(Color(0xFF111118), RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    LazyColumn(state = listState) {
                        items(chatLog) { line ->
                            // Colour-code so the LLM's thought process is easy to read:
                            //  You = blue, Thinking = cyan, Sees = green, Robot = orange.
                            val c = when (line.from) {
                                "You" -> Color(0xFF66CCFF)
                                "Thinking" -> Color(0xFF00E5FF)
                                "Sees" -> Color(0xFF7CFF7C)
                                "Motors" -> Color(0xFFFFD54F)   // yellow = the raw numbers sent
                                else -> orange
                            }
                            Text(
                                "${line.from}: ${line.text}",
                                color = c, fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(vertical = 2.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                // Chat input
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Tell the robot… e.g. go to the door") },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            color = Color.White, fontFamily = FontFamily.Monospace
                        ),
                        keyboardActions = KeyboardActions(onSend = {
                            if (input.isNotBlank()) { sendChat(input.trim()); input = "" }
                        }),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            imeAction = ImeAction.Send
                        )
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { if (input.isNotBlank()) { sendChat(input.trim()); input = "" } },
                        enabled = !busy.value,
                        colors = ButtonDefaults.buttonColors(containerColor = orange),
                        shape = RoundedCornerShape(8.dp)
                    ) { Text(if (busy.value) "…" else "SEND", fontFamily = FontFamily.Monospace) }
                }
            }
        }
    }
}