package com.exze.app

import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebView
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

const val APP_VERSION = "1.1.0"
private val HEIGHTS = intArrayOf(2160, 1440, 1080, 720, 480, 360, 240, 144)
private val MEDIA_EXT = setOf("mp4", "mkv", "webm", "mp3", "m4a", "opus", "ogg", "aac", "flac", "wav")

class Job(
    val id: String, val url: String, val tile: JSONObject, val title: String, val thumb: String?,
    val label: String, val section: JSONObject?, val est: Long, val subdir: String?, val prefix: String
) {
    @Volatile var status = "queued"
    @Volatile var pct = 0.0
    @Volatile var speed = 0.0
    @Volatile var eta = -1L
    @Volatile var error: String? = null
    @Volatile var intent: String? = null
}

private fun JSONObject.codec(k: String): String { val v = optString(k, "none"); return if (v == "null" || v.isEmpty()) "none" else v }
private fun JSONObject.num(k: String): Double { val d = optDouble(k, 0.0); return if (d.isNaN()) 0.0 else d }
private fun JSONObject.strOrNull(k: String): String? = if (isNull(k)) null else getString(k)
private fun JSONArray.strOrNull(i: Int): String? = if (isNull(i)) null else getString(i)
private fun objs(a: JSONArray?): List<JSONObject> = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }
private fun fsize(f: JSONObject, dur: Double): Long {
    val a = f.num("filesize"); if (a > 0) return a.toLong()
    val b = f.num("filesize_approx"); if (b > 0) return b.toLong()
    return (f.num("tbr") * 125 * dur).toLong()
}
private fun stamp(s: Double): String {
    val t = s.toLong(); val h = t / 3600; val m = t % 3600 / 60; val x = t % 60
    return if (h > 0) "%dh%02dm%02ds".format(h, m, x) else "%dm%02ds".format(m, x)
}
private fun cleanErr(e: Exception): String {
    val m = e.message ?: e.toString()
    return m.substringAfterLast("ERROR:", m).trim().take(300)
}

/** Android counterpart of the desktop Api class: the UI calls these methods by name. */
class Bridge(private val act: Activity, private val web: WebView) {
    private val pool = Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())
    private val cfgFile = File(act.filesDir, "settings.json")
    private val libFile = File(act.filesDir, "library.json")
    private var cfg = JSONObject("""{"subfolders":true,"template":"%(title)s","theme":"liquid-dark","accent":"","blur":24,"hide_notice":false,"concurrent":2,"folder":"Downloads/EXZE"}""")
    private val lib = mutableListOf<JSONObject>()
    private val jobs = java.util.Collections.synchronizedMap(LinkedHashMap<String, Job>())
    private val lock = Object()
    private var active = 0
    @Volatile private var inited = false
    @Volatile var pendingShare: String? = null

    init {
        try { val saved = JSONObject(cfgFile.readText()); saved.keys().forEach { cfg.put(it, saved.get(it)) } } catch (_: Exception) {}
        cfg.put("folder", "Downloads/EXZE")
        try { objs(JSONArray(libFile.readText())).forEach { lib.add(it) } } catch (_: Exception) {}
    }

    // ---------- JS entry point ----------
    @JavascriptInterface
    fun call(id: Int, method: String, argsJson: String) {
        pool.execute {
            val res: Any? = try { dispatch(method, JSONArray(argsJson)) } catch (e: Exception) { JSONObject().put("error", cleanErr(e)) }
            val text = when (res) { null -> "null"; is String -> JSONObject.quote(res); else -> res.toString() }
            ui.post { web.evaluateJavascript("window.__resolve($id,$text)", null) }
        }
    }

    private fun dispatch(m: String, a: JSONArray): Any? = when (m) {
        "get_settings" -> cfg
        "save_settings" -> { val n = a.getJSONObject(0); n.keys().forEach { cfg.put(it, n.get(it)) }; cfg.put("folder", "Downloads/EXZE"); cfgFile.writeText(cfg.toString()); cfg }
        "pick_folder" -> null
        "app_info" -> JSONObject().put("app", APP_VERSION).put("ytdlp", version()).put("updated", false).put("platform", "android").put("compress", false)
        "update_ytdlp" -> updateEngine()
        "get_shared" -> { val u = pendingShare; pendingShare = null; u }
        "fetch_info" -> fetchInfo(a.getString(0))
        "fetch_playlist" -> fetchPlaylist(a.getString(0))
        "start_download" -> startDownload(a.getString(0), a.getJSONObject(1), a.optString(2, ""), a.strOrNull(3), a.optJSONObject(4) ?: JSONObject())
        "start_playlist" -> startPlaylist(a.getJSONArray(0), a.getJSONObject(1), a.getJSONObject(2))
        "get_jobs" -> getJobs()
        "pause" -> { jobs[a.getString(0)]?.let { it.intent = "paused"; kill(it) }; null }
        "resume" -> { jobs[a.getString(0)]?.let { if (it.status == "paused" || it.status == "error") spawn(it) }; null }
        "cancel" -> { cancel(a.getString(0)); null }
        "get_library" -> synchronized(lib) { JSONArray(lib) }
        "play" -> { play(a.getString(0)); null }
        "open_location" -> { ui.post { act.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; null }
        "delete_item" -> { deleteItem(a.getString(0)); true }
        else -> throw Exception("Unknown method $m")
    }

    private fun ensureInit() {
        if (inited) return
        synchronized(this) {
            if (!inited) {
                YoutubeDL.getInstance().init(act.applicationContext)
                FFmpeg.getInstance().init(act.applicationContext)
                inited = true
            }
        }
    }

    private fun version(): String = try { ensureInit(); YoutubeDL.getInstance().version(act.applicationContext) ?: "unknown" } catch (_: Exception) { "unknown" }

    private fun updateEngine(): JSONObject = try {
        ensureInit()
        val st = YoutubeDL.getInstance().updateYoutubeDL(act.applicationContext)
        JSONObject().put("ok", true).put("msg", if (st?.toString() == "DONE") "Updated to ${version()}. Restart EXZE to use it." else "Already up to date (${version()}).")
    } catch (e: Exception) { JSONObject().put("ok", false).put("msg", "Update failed: ${cleanErr(e)}") }

    // ---------- metadata ----------
    private fun runJson(url: String, vararg opts: String): JSONObject {
        ensureInit()
        val r = YoutubeDLRequest(url)
        r.addOption("--dump-single-json"); r.addOption("--no-warnings"); r.addOption("--skip-download")
        opts.forEach { r.addOption(it) }
        val out = YoutubeDL.getInstance().execute(r).out
        val line = out.lines().lastOrNull { it.trim().startsWith("{") } ?: throw Exception("No data returned for this link")
        return JSONObject(line)
    }

    private fun fetchPlaylist(url: String): JSONObject = try {
        JSONObject().put("playlist", pl(runJson(url, "--flat-playlist"), url))
    } catch (e: Exception) { JSONObject().put("error", cleanErr(e)) }

    private fun pl(info: JSONObject, url: String): JSONObject {
        val raw = info.optJSONArray("entries")
        val es = JSONArray()
        for (i in 0 until (raw?.length() ?: 0)) {
            val e = raw!!.optJSONObject(i) ?: continue
            var u = e.strOrNull("url") ?: e.strOrNull("webpage_url") ?: continue
            val title = e.optString("title", u)
            if (title == "[Private video]" || title == "[Deleted video]") continue
            if (!u.startsWith("http") && !e.isNull("id")) u = "https://www.youtube.com/watch?v=" + e.getString("id")
            val th = objs(e.optJSONArray("thumbnails")).lastOrNull()?.strOrNull("url")
            es.put(JSONObject().put("index", i + 1).put("url", u).put("title", title).put("duration", e.num("duration")).put("thumb", th ?: JSONObject.NULL))
        }
        return JSONObject().put("title", info.optString("title", "Playlist")).put("uploader", info.strOrNull("uploader") ?: info.strOrNull("channel") ?: JSONObject.NULL)
            .put("count", es.length()).put("total", raw?.length() ?: 0).put("entries", es).put("url", url)
    }

    private fun fetchInfo(url: String): JSONObject {
        val info = try { runJson(url.trim(), "--no-playlist", "--flat-playlist") } catch (e: Exception) { return JSONObject().put("error", cleanErr(e)) }
        if (info.optString("_type") == "playlist") return JSONObject().put("playlist", pl(info, url.trim()))
        val lid = try { Uri.parse(url).getQueryParameter("list") } catch (_: Exception) { null }
        val plUrl = if (lid != null && url.contains("youtu") && !lid.startsWith("RD")) "https://www.youtube.com/playlist?list=$lid" else null
        val dur = info.num("duration")
        val fm = objs(info.optJSONArray("formats"))
        val vids = fm.filter { it.codec("vcodec") != "none" }
        val aud = fm.filter { it.codec("vcodec") == "none" && it.codec("acodec") != "none" }
        val abr = { f: JSONObject -> if (f.num("abr") > 0) f.num("abr") else f.num("tbr") }
        val aM4a = aud.filter { it.optString("ext") == "m4a" }.maxByOrNull(abr)
        val aOpus = aud.filter { it.optString("ext") in setOf("webm", "opus") }.maxByOrNull(abr)
        val aAny = aud.maxByOrNull(abr)

        val video = JSONArray()
        for (h in HEIGHTS) {
            val c = vids.filter { val ph = it.num("height"); ph > h * 0.9 && ph < h * 1.1 }
            if (c.isEmpty()) continue
            val avc = c.filter { it.codec("vcodec").startsWith("avc") }
            val orig = (avc.ifEmpty { c }).maxByOrNull { it.num("tbr") }!!
            val o = vtile("original", h, orig, aM4a ?: aAny, if (avc.isNotEmpty()) "MP4" else "MKV", dur)
            video.put(o)
            val mod = c.filter { val v = it.codec("vcodec"); v.startsWith("vp") || v.startsWith("av01") }
            val sm = mod.minByOrNull { fsize(it, dur) }
            if (sm != null) {
                val t = vtile("smaller", h, sm, aOpus ?: aAny, "MKV", dur)
                if (t.getLong("size") > 0 && t.getLong("size") < o.getLong("size") * 0.95) video.put(t)
            }
        }

        val audio = JSONArray()
        fun at(id: String, group: String, label: String, br: String, codec: String, q: String?, size: Long, est: Boolean = true) =
            audio.put(JSONObject().put("id", id).put("kind", "audio").put("group", group).put("label", label).put("bitrate", br)
                .put("codec", codec).put("quality", q ?: JSONObject.NULL).put("size", size).put("est", est).put("duration", dur))
        for (k in intArrayOf(320, 256, 192, 128, 96, 64)) at("mp3-$k", "MP3", "MP3", "$k kbps", "mp3", "$k", (k * 125 * dur).toLong())
        at("m4a", "AAC / M4A", "M4A original", "best", "m4a", null, (aM4a ?: aAny)?.let { fsize(it, dur) } ?: 0, false)
        for (k in intArrayOf(128, 64)) at("aac-$k", "AAC / M4A", "AAC", "$k kbps", "m4a", "$k", (k * 125 * dur).toLong())
        at("opus", "OPUS", "OPUS original", "best", "opus", null, (aOpus ?: aAny)?.let { fsize(it, dur) } ?: 0, false)
        for (k in intArrayOf(96, 64, 48)) at("opus-$k", "OPUS", "OPUS", "$k kbps", "opus", "$k", (k * 125 * dur).toLong())

        return JSONObject().put("url", url.trim()).put("title", info.optString("title")).put("uploader", info.strOrNull("uploader") ?: info.strOrNull("channel") ?: JSONObject.NULL)
            .put("duration", dur).put("thumb", info.strOrNull("thumbnail") ?: JSONObject.NULL).put("video", video).put("audio", audio)
            .put("playlist_url", plUrl ?: JSONObject.NULL)
    }

    private fun vtile(mode: String, h: Int, src: JSONObject, audio: JSONObject?, container: String, dur: Double): JSONObject {
        val combined = src.codec("acodec") != "none"
        val skipAudio = combined || audio == null
        val fmt = if (skipAudio) src.getString("format_id") else "${src.getString("format_id")}+${audio!!.getString("format_id")}"
        val total = fsize(src, dur) + if (skipAudio) 0 else fsize(audio!!, dur)
        val v = src.codec("vcodec")
        val codec = when { v.startsWith("avc") -> "H.264"; v.startsWith("vp") -> "VP9"; v.startsWith("av01") -> "AV1"; else -> v.substringBefore(".") }
        val name = when (h) { 2160 -> "4K 2160p"; 1440 -> "2K 1440p"; else -> "${h}p" }
        return JSONObject().put("id", "$mode-$h-0").put("kind", "video").put("mode", mode).put("level", JSONObject.NULL).put("height", h)
            .put("label", name).put("container", container).put("codec", codec).put("fmt", fmt).put("size", total).put("est", false)
            .put("duration", dur).put("compress", false).put("crf", JSONObject.NULL)
    }

    // ---------- queue ----------
    private fun startDownload(url: String, tile: JSONObject, title: String, thumb: String?, opts: JSONObject): String {
        val id = UUID.randomUUID().toString().take(8)
        var label = if (tile.getString("kind") == "video") "${tile.getString("label")} · ${tile.getString("container")} · ${tile.getString("codec")}"
        else "${tile.getString("label")} · ${tile.getString("bitrate")}"
        var sec: JSONObject? = opts.optJSONObject("section")
        if (sec != null) {
            val s = sec.getDouble("start"); val e = sec.getDouble("end")
            if (s < 0 || e <= s) sec = null
            else { sec = JSONObject().put("start", s).put("end", e).put("precise", sec.optBoolean("precise", true)); label += " · clip ${stamp(s)}-${stamp(e)}" }
        }
        val job = Job(id, url, tile, title, thumb, label, sec, opts.optLong("est", 0), opts.strOrNull("subdir"), opts.optString("prefix", ""))
        jobs[id] = job
        spawn(job)
        return id
    }

    private fun startPlaylist(entries: JSONArray, preset: JSONObject, opts: JSONObject): Int {
        val tile = if (preset.getString("kind") == "audio") {
            val q = if (preset.isNull("quality")) null else preset.getString("quality")
            val codec = preset.getString("codec")
            JSONObject().put("kind", "audio").put("codec", codec).put("quality", q ?: JSONObject.NULL)
                .put("label", when (codec) { "mp3" -> "MP3"; "m4a" -> "AAC"; else -> "OPUS" }).put("bitrate", if (q != null) "$q kbps" else "best")
        } else {
            val h = preset.getInt("height")
            JSONObject().put("kind", "video").put("height", h).put("container", "MP4").put("label", "${h}p").put("codec", "H.264")
                .put("fmt", "bv*[height<=$h]+ba/b[height<=$h]").put("sort", JSONArray(listOf("res", "vcodec:h264", "acodec:aac"))).put("compress", false)
        }
        val sub = if (opts.optBoolean("subfolder")) opts.optString("title", "Playlist").replace(Regex("[\\\\/:*?\"<>|]"), "_").trim() else null
        val pad = opts.optInt("pad", 2)
        for (e in objs(entries)) {
            val prefix = if (opts.optBoolean("numbering")) e.getInt("index").toString().padStart(pad, '0') + " - " else ""
            val o = JSONObject().put("prefix", prefix)
            if (sub != null) o.put("subdir", sub)
            startDownload(e.getString("url"), tile, e.optString("title"), e.strOrNull("thumb"), o)
        }
        return entries.length()
    }

    private fun spawn(job: Job) {
        job.status = "queued"; job.intent = null; job.error = null
        refreshService()
        pool.execute { run(job) }
    }

    private fun getJobs(): JSONArray {
        val arr = JSONArray()
        synchronized(jobs) { jobs.values.toList() }.forEach {
            arr.put(JSONObject().put("id", it.id).put("title", it.title).put("thumb", it.thumb ?: JSONObject.NULL).put("label", it.label)
                .put("status", it.status).put("pct", Math.round(it.pct * 10) / 10.0).put("speed", it.speed)
                .put("eta", if (it.eta >= 0) it.eta else JSONObject.NULL).put("error", it.error ?: JSONObject.NULL))
        }
        return arr
    }

    private fun kill(j: Job) { try { YoutubeDL.getInstance().destroyProcessById(j.id) } catch (_: Exception) {} }

    private fun cancel(id: String) {
        val j = jobs[id] ?: return
        if (j.status == "paused" || j.status == "error") { jobs.remove(id); File(act.cacheDir, "dl/$id").deleteRecursively() }
        else { j.intent = "cancel"; kill(j) }
    }

    private fun refreshService() {
        val any = synchronized(jobs) { jobs.values.toList() }.any { it.status in setOf("queued", "downloading", "processing") }
        val i = Intent(act, KeepAliveService::class.java)
        ui.post { try { if (any) act.startForegroundService(i) else act.stopService(i) } catch (_: Exception) {} }
    }

    private fun run(job: Job) {
        synchronized(lock) {
            while (active >= maxOf(1, cfg.optInt("concurrent", 2)) && job.intent == null) lock.wait(500)
            if (job.intent != null) {
                if (job.intent == "cancel") { jobs.remove(job.id); File(act.cacheDir, "dl/${job.id}").deleteRecursively() } else job.status = "paused"
                return
            }
            active++
        }
        try { download(job) } finally {
            synchronized(lock) { active--; lock.notifyAll() }
            refreshService()
        }
    }

    private fun download(job: Job) {
        val t = job.tile; val sec = job.section
        val video = t.getString("kind") == "video"
        val tmp = File(act.cacheDir, "dl/${job.id}").apply { mkdirs() }
        try {
            ensureInit()
            var name = job.prefix + cfg.optString("template", "%(title)s")
            if (sec != null) name += " [${stamp(sec.getDouble("start"))}-${stamp(sec.getDouble("end"))}]"
            val r = YoutubeDLRequest(job.url)
            r.addOption("--no-playlist"); r.addOption("--no-mtime"); r.addOption("--embed-metadata")
            r.addOption("-o", File(tmp, "$name.%(ext)s").absolutePath)
            if (video) {
                r.addOption("-f", t.getString("fmt"))
                r.addOption("--merge-output-format", t.getString("container").lowercase())
                t.optJSONArray("sort")?.let { s -> r.addOption("-S", (0 until s.length()).joinToString(",") { s.getString(it) }) }
            } else {
                r.addOption("-x"); r.addOption("--audio-format", t.getString("codec"))
                if (!t.isNull("quality")) r.addOption("--audio-quality", t.getString("quality") + "K")
            }
            if (sec != null) {
                r.addOption("--download-sections", "*${sec.getDouble("start")}-${sec.getDouble("end")}")
                if (sec.optBoolean("precise", true)) r.addOption("--force-keyframes-at-cuts")
            }
            YoutubeDL.getInstance().execute(r, job.id) { p, eta, line ->
                if (line.startsWith("[Merger]") || line.startsWith("[ExtractAudio]") || line.startsWith("[VideoRemuxer]") || line.startsWith("[Fixup")) {
                    job.status = "processing"; job.speed = 0.0
                } else if (p >= 0) {
                    job.status = "downloading"; job.pct = p.toDouble().coerceAtMost(100.0); job.eta = eta
                    Regex("at\\s+([\\d.]+)\\s*([KMG]?)i?B/s").find(line)?.let { m ->
                        val mult = when (m.groupValues[2]) { "K" -> 1024.0; "M" -> 1048576.0; "G" -> 1073741824.0; else -> 1.0 }
                        job.speed = (m.groupValues[1].toDoubleOrNull() ?: 0.0) * mult
                    }
                }
            }
            job.status = "processing"
            val out = tmp.listFiles()?.filter { it.isFile && it.extension.lowercase() in MEDIA_EXT }?.maxByOrNull { it.length() }
                ?: throw Exception("The download finished but no media file was produced")
            val size = out.length()
            val (uri, mime) = publish(out, job.subdir, if (video) "Video" else "Audio")
            val rec = JSONObject().put("id", job.id).put("title", job.title).put("thumb", job.thumb ?: JSONObject.NULL).put("label", job.label)
                .put("size", size).put("path", uri).put("mime", mime).put("ts", System.currentTimeMillis() / 1000)
            synchronized(lib) { lib.add(0, rec); libFile.writeText(JSONArray(lib).toString()) }
            jobs.remove(job.id)
            tmp.deleteRecursively()
        } catch (e: Exception) {
            when (job.intent) {
                "cancel" -> { jobs.remove(job.id); tmp.deleteRecursively() }
                "paused" -> { job.status = "paused"; job.speed = 0.0 }
                else -> { job.status = "error"; job.error = cleanErr(e); job.speed = 0.0 }
            }
        }
    }

    /** Copies the finished file into the public Downloads/EXZE folder (no storage permission needed on Android 10+). */
    private fun publish(f: File, subdir: String?, kind: String): Pair<String, String> {
        var rel = "Download/EXZE"
        if (cfg.optBoolean("subfolders", true)) rel += "/$kind"
        if (subdir != null) rel += "/$subdir"
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, f.name); put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, rel); put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val res = act.contentResolver
        val uri = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw Exception("Could not create the file in Downloads")
        res.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0)
        res.update(uri, cv, null, null)
        return Pair(uri.toString(), mime)
    }

    private fun find(id: String) = synchronized(lib) { lib.firstOrNull { it.getString("id") == id } }

    private fun play(id: String) {
        val r = find(id) ?: return
        ui.post {
            try {
                act.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(r.getString("path")), r.optString("mime", "*/*"))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }
    }

    private fun deleteItem(id: String) {
        val r = find(id) ?: return
        try { act.contentResolver.delete(Uri.parse(r.getString("path")), null, null) } catch (_: Exception) {}
        synchronized(lib) { lib.remove(r); libFile.writeText(JSONArray(lib).toString()) }
    }
}
