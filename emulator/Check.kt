package ca.gureet.plasma.player.mpv

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import ca.gureet.plasma.core.model.BufferSize
import ca.gureet.plasma.core.model.Deinterlacing
import ca.gureet.plasma.core.model.VideoDecoding
import ca.gureet.plasma.player.EngineState
import ca.gureet.plasma.player.PlayRequest
import ca.gureet.plasma.stream.LocalReader
import ca.gureet.plasma.stream.StreamHub
import ca.gureet.plasma.stream.UpstreamRequest
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.net.URI
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** One surface, as Plasma has one for all its video. */
class Screen : Activity() {
    lateinit var frame: FrameLayout
    lateinit var view: SurfaceView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        frame = FrameLayout(this)
        view = SurfaceView(this)
        frame.addView(view)
        setContentView(frame)
    }
}

/**
 * Plasma's own MpvEngine and stream hub on Android, with a real surface, MediaCodec and AudioTrack,
 * against a stand-in server on the computer the emulator runs on. Each line says OK or BAD.
 */
class Check : Instrumentation() {
    private val server = "http://10.0.2.2:9100"
    private val tls = "https://10.0.2.2:9143"
    private var tag = "?"
    private var only: Set<String> = emptySet()
    private var bad = 0
    private var good = 0

    /** How the parts that aren't about decoding decode: in hardware, or in software on a device without a decoder mpv takes. */
    private var usual = VideoDecoding.Hardware
    private val id by lazy { "$tag${Build.VERSION.SDK_INT}p${Process.myPid()}" }
    private lateinit var screen: Screen
    private val copies = HandlerThread("pixels").apply { start() }

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        tag = arguments?.getString("tag") ?: tag
        only = arguments?.getString("only")?.split(",")?.toSet().orEmpty()
        if (arguments?.getString("decoding") == "software") usual = VideoDecoding.Software
        start()
    }

    override fun onStart() {
        super.onStart()
        val result = Bundle()
        try {
            all()
            say("DONE", "$good OK, $bad BAD")
        } catch (stopped: Throwable) {
            say("STOPPED", Log.getStackTraceString(stopped))
        }
        result.putString("stream", "\n$tag: $good OK, $bad BAD\n")
        finish(Activity.RESULT_OK, result)
    }

    private val began = now()

    private fun say(what: String, facts: String) = Log.i("MPVCHECK", "[$tag] %5.0f s  %-36s %s".format(now() - began, what, facts))

    private fun check(what: String, ok: Boolean, vararg facts: Any?) {
        if (ok) good++ else bad++
        say("${if (ok) "OK " else "BAD"} $what", facts.joinToString("  "))
    }

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun now() = SystemClock.elapsedRealtimeNanos() / 1e9

    private fun requests(id: String): Int = Regex("\"GET\"").findAll(URI("$server/log/$id").toURL().readText()).count()

    /** The screen's video, small: how many colors it has, and a sum that changes when the picture does. */
    private fun picture(): Pair<Int, Int> {
        val small = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        var code = -1
        onMain { runCatching { PixelCopy.request(screen.view, small, { code = it; copied.countDown() }, Handler(copies.looper)) }.onFailure { copied.countDown() } }
        copied.await(4, TimeUnit.SECONDS)
        if (code != PixelCopy.SUCCESS) return -1 to code
        val pixels = IntArray(64 * 36)
        small.getPixels(pixels, 0, 64, 0, 0, 64, 36)
        return pixels.toSet().size to pixels.contentHashCode()
    }

    /** The picture is on the screen, and moves. */
    private fun moving(): Pair<Boolean, String> {
        val first = picture()
        Thread.sleep(700)
        val second = picture()
        return (first.first > 40 && second.first > 40 && first.second != second.second) to "screen ${first.first}/${second.first} colors${if (first.second != second.second) ", moving" else ", STILL"}"
    }

    private inner class Run {
        val states = mutableListOf<Pair<Double, String>>()
        val lines = mutableListOf<String>()
        val made = now()
        val engine: MpvEngine = onMain { MpvEngine.create(targetContext, "VLC/3.0.23 LibVLC/3.0.23", { m, l, t -> synchronized(lines) { lines += "$l $m: ${t.take(150)}" } })!! }
        val took = now() - made
        private val scope = CoroutineScope(Dispatchers.Unconfined)
        val mpv = MpvEngine::class.java.getDeclaredField("mpv").apply { isAccessible = true }.get(engine) as MPVLib
        var opened = 0.0
        @Volatile var pictureAt = -1.0

        init {
            onMain { engine.attach(screen.view, null) }
            scope.launch { engine.state.collect { s -> synchronized(states) { states += now() to name(s) } } }
            scope.launch { engine.hasPicture.collect { if (it && pictureAt < 0) pictureAt = now() - opened } }
        }

        fun name(s: EngineState) = when (s) {
            is EngineState.Failed -> "Failed(${s.detail})"
            is EngineState.Buffering -> "Buffering"
            else -> s.toString()
        }

        fun open(url: String, live: Boolean, decoding: VideoDecoding = usual, startMs: Long = 0, deinterlacing: Deinterlacing = Deinterlacing.Auto) {
            synchronized(states) { states.clear() }
            onMain {
                opened = now(); pictureAt = -1.0
                engine.open(PlayRequest(url = url, live = live, buffer = BufferSize.Minimal, decoding = decoding, startMs = startMs, deinterlacing = deinterlacing))
                engine.play()
            }
        }

        fun wait(seconds: Double, until: () -> Boolean = { false }): Boolean {
            val end = now() + seconds
            while (now() < end) { if (until()) return true; Thread.sleep(20) }
            return until()
        }

        fun trail() = synchronized(states) { states.takeLast(9).joinToString(" > ") { (t, s) -> "%s@%.1f".format(s, t - opened) } }
        fun pos() = engine.position.value / 1000.0
        fun kind() = engine.state.value.let { if (it is EngineState.Failed) "Failed" else name(it) }
        fun prop(name: String) = mpv.getPropertyString(name)
        fun how() = "vo=${prop("current-vo")} hwdec=${prop("hwdec-current")} ao=${prop("current-ao")} sound=${prop("audio-out-params/samplerate")}/${prop("audio-out-params/channel-count")}"
        fun playing(after: Double = 1.0) = kind() == "Playing" && pos() > after && engine.hasPicture.value

        fun close(): Boolean {
            scope.cancel()
            onMain { engine.release() }
            val end = now() + 8
            while (now() < end) { if (Thread.getAllStackTraces().keys.none { it.name == "plasma-mpv-release" }) return true; Thread.sleep(50) }
            return false
        }
    }

    /** The first [seconds] of a capture, as the TV's own catch-up and a recording read them from the drive. */
    private class Clip(private val file: File, seconds: Double, of: Double, from: Long) : LocalReader {
        private val input = file.inputStream().also { it.skip(from) }
        private var left = (file.length() / of * seconds).toLong() / 188 * 188 - from
        override fun read(into: ByteArray, waitMs: Long): Int {
            if (left <= 0) return -1
            val n = input.read(into, 0, minOf(into.size.toLong(), left).toInt())
            left -= maxOf(n, 0)
            return n
        }
        override fun close() = input.close()
    }

    private fun part(name: String, block: () -> Unit) {
        if (only.isNotEmpty() && name !in only) return
        try { block() } catch (stopped: Exception) { bad++; say("BAD $name", Log.getStackTraceString(stopped)) }
    }

    private fun all() {
        screen = startActivitySync(Intent(targetContext, Screen::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as Screen
        waitForIdleSync()
        say("device", "Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}), ${Build.MODEL}, of ${Build.SUPPORTED_ABIS.toList()}; this process is ${if (Process.is64Bit()) "64" else "32"}-bit, ${System.getProperty("os.arch")}; libraries from ${targetContext.applicationInfo.nativeLibraryDir}")
        var r = Run()
        check("mpv loads and starts", r.engine.stats()?.version != null, r.engine.stats()?.version, "in %.2f s".format(r.took))

        part("live") {
            r.open("$server/$id/ts/hd.ts/close/7/fin/1", true)
            var ok = r.wait(12.0) { r.playing(2.0) || r.kind() == "Failed" } && r.kind() != "Failed"
            if (!ok) {
                say("note", "no hardware decoder that mpv takes here (${r.trail()}): software from here on")
                usual = VideoDecoding.Software
                r.open("$server/$id/ts/hd.ts/close/7/fin/1", true)
                ok = r.wait(12.0) { r.playing(2.0) }
            }
            val (moves, screenSays) = moving()
            check("channel, ${if (usual == VideoDecoding.Hardware) "hardware into the surface" else "software"}", ok && moves && r.prop("current-vo") == (if (usual == VideoDecoding.Hardware) "mediacodec_embed" else "gpu"), r.kind(), "picture at %.2f s".format(r.pictureAt), r.how(), screenSays, r.engine.stats())
            r.wait(16.0 - (now() - r.opened))
            val (still, says) = moving()
            check("  dropped by its server at 7 s", r.kind() == "Playing" && still && r.pos() > 9 && requests(id) == 2, r.kind(), "at %.1f s".format(r.pos()), "requests ${requests(id)}", says, r.trail(), "counts ${r.engine.counts()}", "sound ahead ${r.engine.soundAhead()} ms")
        }
        part("modes") {
            for ((what, how, vo) in listOf(Triple("copy-back", VideoDecoding.HardwareCopyBack, "gpu"), Triple("software", VideoDecoding.Software, "gpu"), Triple("hardware again", usual, if (usual == VideoDecoding.Hardware) "mediacodec_embed" else "gpu"))) {
                r.open("$server/${id}m$what/ts/live.ts/close/0/fin".replace(" ", ""), true, how)
                val ok = r.wait(10.0) { r.playing(1.0) }
                val (moves, says) = moving()
                check("channel, $what", ok && moves && r.prop("current-vo") == vo, r.kind(), "picture at %.2f s".format(r.pictureAt), r.how(), says, r.trail())
            }
            r.open("$server/${id}i/ts/i50.ts/close/0/fin", true, VideoDecoding.Software, deinterlacing = Deinterlacing.Always)
            val ok = r.wait(10.0) { r.playing(1.0) }
            val (moves, says) = moving()
            check("interlaced, deinterlaced by mpv", ok && moves, r.kind(), r.how(), "deinterlacing ${r.prop("deinterlace-active")} at ${r.prop("estimated-vf-fps")} fps", says)
            for (codec in listOf("hevc.ts", "ac3.ts", "eac3.ts")) {
                r.open("$server/${id}$codec/ts/$codec/close/0/fin", true)
                val fine = r.wait(10.0) { r.playing(1.0) }
                check("channel in $codec", fine, r.kind(), r.engine.video.value, r.engine.audio.value, r.how(), r.trail())
            }
        }
        part("https") {
            r.open("$tls/${id}s/ts/live.ts/close/4/fin/1", true)
            r.wait(10.0)
            check("https channel, dropped at 4 s", r.kind() == "Playing" && r.pos() > 5 && requests("${id}s") == 2, r.kind(), "at %.1f s".format(r.pos()), "requests ${requests("${id}s")}", r.trail())
        }
        part("ends") {
            r.open("$server/${id}e/once/live.ts/close/6", false)
            r.wait(12.0) { r.kind() == "Ended" }
            check("catch-up of 6 s, without its size", r.kind() == "Ended", r.kind(), "at %.1f s".format(r.pos()), "requests ${requests("${id}e")}", r.trail())
        }
        part("fails") {
            for ((what, url) in listOf("nothing listens there" to "http://10.0.2.2:9199/x.ts", "404" to "$server/${id}f/nothing/x", "web page, without its size" to "$server/${id}w/page/close")) {
                r.open(url, true)
                r.wait(8.0) { r.kind() == "Failed" || r.kind() == "Ended" }
                check(what, r.kind() == "Failed", r.trail(), if ("page" in url) "requests ${requests("${id}w")}" else "")
            }
        }
        part("hls") {
            r.open("$server/${id}h/hls/hls/close/close/index.m3u8", true)
            r.wait(12.0) { r.playing(6.0) }
            check("HLS channel, nothing sized", r.playing(6.0), r.kind(), "at %.1f s".format(r.pos()), r.how(), r.trail())
            r.open("$server/${id}v/vod/hls/len/close/index.m3u8", false, startMs = 100_000)
            r.wait(10.0) { r.playing(101.0) }
            check("HLS movie from 100 s", r.playing(101.0), r.kind(), "at %.1f s".format(r.pos()), r.trail())
        }
        part("movie") {
            r.open("$server/${id}o/file/movie.mp4", false, startMs = 20_000)
            r.wait(10.0) { r.playing(21.0) }
            check("movie resumed at 20 s", r.playing(21.0), r.kind(), "at %.1f s of %.1f".format(r.pos(), r.engine.length.value / 1000.0), r.how(), r.trail())
            onMain { r.engine.pause() }
            r.wait(0.6); val held = r.pos(); r.wait(1.0)
            check("  paused", held == r.pos(), r.kind())
            onMain { r.engine.play(); r.engine.seekTo(r.engine.length.value - 4000) }
            r.wait(10.0) { r.kind() == "Ended" }
            check("  sought to 4 s before its end", r.kind() == "Ended", r.kind(), "at %.1f s".format(r.pos()), r.trail())
            r.open("$server/${id}k/file/tracks.mkv", false)
            r.wait(8.0) { r.playing(1.0) }
            val t = r.engine.tracks.value
            val before = r.how()
            t.audio.lastOrNull()?.let { onMain { r.engine.selectAudio(it.id) } }
            t.subtitles.firstOrNull()?.let { onMain { r.engine.selectSubtitles(it.id) } }
            r.wait(3.0)
            val (moves, says) = moving()
            check("  subtitles on, from hardware", r.kind() == "Playing" && moves && r.engine.tracks.value.showingSubtitles != null, "sound ${t.audio.map { it.language }}, subtitles ${t.subtitles.map { it.language to it.codec }}", "$before, then ${r.how()}", says, r.trail())
        }
        part("surface") {
            for ((what, how) in if (usual == VideoDecoding.Software) listOf("software" to usual) else listOf("hardware" to usual, "copy-back" to VideoDecoding.HardwareCopyBack)) {
                // Taken away and made again, as when another app covers Plasma and it comes back
                r.open("$server/${id}u$what/ts/hd.ts/close/0/fin", true, how)
                r.wait(10.0) { r.playing(1.0) }
                r.mpv.requestLogMessages("v")
                say("note", "$what: taking the surface away")
                onMain { screen.frame.removeView(screen.view) }
                r.wait(2.0)
                val without = "${r.kind()} vo=${r.prop("current-vo")} hwdec=${r.prop("hwdec-current")} vid=${r.prop("vid")}"
                say("note", "$what: giving it back")
                onMain { screen.frame.addView(screen.view) }
                r.wait(4.0)
                val (moves, says) = moving()
                check("surface made again, $what", r.kind() == "Playing" && moves, "without it: $without", "with it: ${r.kind()}", r.how(), "vid=${r.prop("vid")}", says)

                // Opened while there's no surface, which comes after
                onMain { screen.frame.removeView(screen.view) }
                r.open("$server/${id}w$what/ts/hd.ts/close/0/fin", true, how)
                r.wait(2.0)
                val before = "${r.kind()} ${r.how()}"
                onMain { screen.frame.addView(screen.view) }
                r.wait(4.0)
                val (shows, showsSays) = moving()
                check("opened before its surface, $what", r.kind() == "Playing" && shows, "without it: $before", "with it: ${r.kind()}", r.how(), showsSays, r.trail())

                // Handed to a second surface while it plays, and back, as the small window does
                r.open("$server/${id}s$what/ts/hd.ts/close/0/fin", true, how)
                r.wait(10.0) { r.playing(1.0) }
                r.mpv.requestLogMessages("v")
                val first = screen.view
                val second = onMain { SurfaceView(screen).also { it.setZOrderOnTop(true); screen.frame.addView(it) } }
                say("note", "$what: to the second surface")
                onMain { r.engine.attach(second, null) }
                r.wait(4.0)
                screen.view = second
                val (there, thereSays) = moving()
                check("moved to a second surface, $what", r.kind() == "Playing" && there, r.kind(), r.how(), "vid=${r.prop("vid")}", thereSays)
                say("note", "$what: back to the first")
                screen.view = first
                onMain { r.engine.attach(first, null); screen.frame.removeView(second) }
                r.wait(4.0)
                val (back, backSays) = moving()
                check("  and back to the first, $what", r.kind() == "Playing" && back, r.kind(), r.how(), "vid=${r.prop("vid")}", backSays, r.trail())
                r.mpv.requestLogMessages("error")
            }
        }
        part("zap") {
            val files = listOf("live.ts" to 640, "low.ts" to 320, "hd.ts" to 1280)
            val random = Random(7)
            var changes = 0; var falseFails = 0; var falseEnds = 0
            val wrong = mutableListOf<String>()
            val settled = mutableListOf<Double>()
            val rounds = 14
            for (round in 1..rounds) {
                val gap = listOf(20, 60, 200, 600)[round % 4]
                repeat(5) { r.open("$server/${id}q${changes++}/ts/${files[random.nextInt(3)].first}/close/0/fin", true); Thread.sleep(random.nextInt(gap).toLong()) }
                val (last, width) = files[round % 3]
                r.open("$server/${id}q${changes++}/ts/$last/close/0/fin", true)
                if (r.wait(9.0) { r.kind() == "Playing" && r.pos() > 0 && r.engine.hasPicture.value && r.engine.video.value?.width == width }) settled += now() - r.opened else wrong += "$last: ${r.kind()} ${r.engine.video.value} ${r.trail()}"
                Thread.sleep(80)
                if ("Failed" in r.trail()) falseFails++
                if ("Ended" in r.trail()) falseEnds++
            }
            check("$changes quick channel changes", wrong.isEmpty() && falseFails == 0 && falseEnds == 0, "always settled on the last: ${wrong.isEmpty()}", "false failures $falseFails", "false ends $falseEnds", "picture after %.2f s on average, %.2f s at most".format(settled.average(), settled.maxOrNull() ?: -1.0), wrong.take(3))
        }
        part("hub") {
            val hub = StreamHub(OkHttpClient())
            val clip = File(targetContext.cacheDir, "live.ts")
            URI("$server/x/file/live.ts").toURL().openStream().use { from -> clip.outputStream().use { from.copyTo(it) } }
            val live = hub.open(UpstreamRequest("$server/${id}b/ts/hd.ts/close/5/fin/1", shareKey = "a"))
            r.open(live.url, live = true)
            r.wait(11.0)
            val (moves, says) = moving()
            check("channel through the hub, dropped at 5 s", r.kind() == "Playing" && moves && r.pos() > 6, r.kind(), "at %.1f s".format(r.pos()), "hub reconnected ${live.reconnects} times", r.how(), says, r.trail())
            val next = hub.open(UpstreamRequest("$server/${id}c/ts/low.ts/close/0/fin", shareKey = "b"))
            live.close(); r.open(next.url, live = true)
            r.wait(8.0) { r.playing(1.0) }
            check("  zapped to the next through the hub", r.playing(1.0) && r.engine.video.value?.width == 320, r.kind(), r.engine.video.value, r.trail())
            next.close()
            var read = 0
            val local = hub.serve { at -> read++; Clip(clip, 8.0, 120.0, at ?: 0) }
            r.open(local.url, live = false)
            r.wait(14.0) { r.kind() == "Ended" }
            check("the TV's own catch-up of 8 s", r.kind() == "Ended", r.kind(), "at %.1f s".format(r.pos()), "read from its start $read times", r.trail())
            local.close()
        }
        part("again") {
            var closed = 0; var played = 0
            repeat(4) {
                if (r.close()) closed++
                r = Run()
                r.open("$server/${id}r$it/ts/live.ts/close/0/fin", true)
                if (r.wait(10.0) { r.playing(0.5) }) played++
            }
            check("closed and started again, 4 times", closed == 4 && played == 4, "closed $closed", "played $played")
        }
        val said = synchronized(r.lines) { r.lines.groupingBy { it }.eachCount() }
        said.entries.sortedByDescending { it.value }.take(25).forEach { (line, n) -> say("mpv said", "$n x $line") }
        r.close()
    }
}
