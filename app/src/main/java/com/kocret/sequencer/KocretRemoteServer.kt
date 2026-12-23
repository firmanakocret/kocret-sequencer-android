package com.kocret.sequencer

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

class KocretRemoteServer(
    private val engine: KocretAudioEngine,
    private val onStateMutated: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    @Volatile var pinCode: String = "1234"
    val port: Int = 8088

    val isRunning: Boolean get() = running.get()

    fun getLocalIpAddress(): String {
        return try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val nif = en.nextElement()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: "127.0.0.1"
                    }
                }
            }
            "127.0.0.1"
        } catch (_: Throwable) {
            "127.0.0.1"
        }
    }

    fun start(): Boolean {
        if (running.getAndSet(true)) return true
        return try {
            val ss = ServerSocket(port)
            serverSocket = ss
            serverThread = Thread {
                while (running.get()) {
                    try {
                        val sock = ss.accept()
                        Thread { handleClient(sock) }.start()
                    } catch (_: Throwable) {
                        break
                    }
                }
            }.apply {
                name = "KocretRemoteHTTP"
                start()
            }
            true
        } catch (_: Throwable) {
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
    }

    private fun handleClient(sock: Socket) {
        try {
            sock.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            val fullPath = if (parts.size >= 2) parts[1] else "/"
            val path = fullPath.substringBefore("?")
            val query = fullPath.substringAfter("?", "")
            val params = parseQuery(query)

            // Read remaining headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val out = sock.getOutputStream()
            when (path) {
                "/", "/index.html" -> sendResponse(out, "200 OK", "text/html; charset=utf-8", buildRemoteHtml())
                "/api/auth" -> {
                    val p = params["pin"] ?: ""
                    if (p == pinCode) {
                        sendResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    } else {
                        sendResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"PIN salah"}""")
                    }
                }
                "/api/state" -> {
                    if ((params["pin"] ?: "") != pinCode) {
                        sendResponse(out, "401 Unauthorized", "application/json", """{"ok":false}""")
                    } else {
                        sendResponse(out, "200 OK", "application/json", buildStateJson())
                    }
                }
                "/api/cmd" -> {
                    if ((params["pin"] ?: "") != pinCode) {
                        sendResponse(out, "401 Unauthorized", "application/json", """{"ok":false}""")
                    } else {
                        handleCommand(params["a"] ?: "", params["v"] ?: "")
                        sendResponse(out, "200 OK", "application/json", buildStateJson())
                    }
                }
                else -> sendResponse(out, "404 Not Found", "text/plain", "Not Found")
            }
        } catch (_: Throwable) {
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        val m = HashMap<String, String>()
        if (q.isEmpty()) return m
        for (pair in q.split("&")) {
            val kv = pair.split("=", limit = 2)
            if (kv.size == 2) {
                m[URLDecoder.decode(kv[0], "UTF-8")] = URLDecoder.decode(kv[1], "UTF-8")
            }
        }
        return m
    }

    private fun sendResponse(out: OutputStream, status: String, mime: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\nAccess-Control-Allow-Origin: *\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun handleCommand(action: String, value: String) {
        when (action) {
            "play" -> engine.togglePlay()
            "stop" -> engine.stopAndRewind()
            "panic" -> engine.panicStopAll()
            "click" -> engine.clickEnabled = !engine.clickEnabled
            "groove" -> engine.toggleGroove()
            "loop" -> engine.loopEnabled = !engine.loopEnabled
            "bpm" -> engine.currentSong.bpm = (value.toDoubleOrNull() ?: engine.currentSong.bpm).coerceIn(40.0, 260.0)
            "seek" -> engine.seekToSec(value.toDoubleOrNull() ?: 0.0)
            "song" -> engine.selectSong(value.toIntOrNull() ?: 0)
            "sec" -> {
                val idx = value.toIntOrNull() ?: return
                val sec = engine.currentSong.sections.getOrNull(idx) ?: return
                engine.seekToSec(sec.startSec)
            }
            "var" -> {
                engine.editingPatKey = value
                if (KocretPalette.isFillKey(value)) {
                    engine.queueFill(value)
                } else {
                    engine.activeVarKey = value
                    if (!engine.isGrooveRunning) engine.startGroove()
                }
            }
            "split" -> {
                val next = (engine.splitRouting.ordinal + 1) % SplitRoutingMode.values().size
                engine.splitRouting = SplitRoutingMode.values()[next]
            }
            "masterVol" -> engine.masterVolume = (value.toFloatOrNull() ?: 0.9f).coerceIn(0f, 1.2f)
            "grooveVol" -> engine.grooveVolume = (value.toFloatOrNull() ?: 0.9f).coerceIn(0f, 1.2f)
            "clickVol" -> engine.clickVolume = (value.toFloatOrNull() ?: 0.7f).coerceIn(0f, 1.2f)
        }
        onStateMutated()
    }

    private fun buildStateJson(): String {
        val s = engine.currentSong
        val secs = JSONArray()
        for (sec in s.sections) {
            secs.put(JSONObject().apply {
                put("name", sec.name)
                put("startSec", sec.startSec)
                put("repeat", sec.repeatCount)
            })
        }
        val songArr = JSONArray()
        for (sg in engine.songs) songArr.put(sg.title)
        return JSONObject().apply {
            put("title", s.title)
            put("bpm", s.bpm)
            put("playhead", engine.playheadSec)
            put("duration", s.durationSec)
            put("playing", engine.isPlaying)
            put("click", engine.clickEnabled)
            put("groove", engine.isGrooveRunning)
            put("loop", engine.loopEnabled)
            put("activeVar", engine.activeVarKey)
            put("splitLabel", engine.splitRouting.label)
            put("masterVol", engine.masterVolume.toDouble())
            put("grooveVol", engine.grooveVolume.toDouble())
            put("clickVol", engine.clickVolume.toDouble())
            put("lyrics", KocretChordTransposer.transposeLyrics(s.lyricsText, s.transposeSemitones))
            put("sections", secs)
            put("songs", songArr)
            put("songIdx", engine.activeSongIndex)
        }.toString()
    }

    private fun buildRemoteHtml(): String = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1"><title>Kocret Sequencer Remote</title>
<style>
*{box-sizing:border-box;font-family:-apple-system,BlinkMacSystemFont,sans-serif}
body{margin:0;background:#0d1017;color:#eef2ff;padding:10px}
.bar{display:flex;flex-wrap:wrap;gap:6px;align-items:center;margin-bottom:8px}
button{border:1px solid #334155;background:#1e293b;color:#f8fafc;border-radius:8px;padding:9px 12px;font-weight:700;font-size:13px}
button.on{background:#f59e0b;color:#000;border-color:#fde68a}
button.fill{background:#3b1d5e;border-color:#a855f7}
button.red{background:#991b1b;border-color:#f87171}
.card{background:#141925;border:1px solid #263046;border-radius:10px;padding:10px;margin-bottom:8px}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(88px,1fr));gap:6px}
pre{white-space:pre-wrap;font-size:15px;line-height:1.5;margin:0;color:#fde68a}
#lock{position:fixed;inset:0;background:rgba(9,11,17,.96);display:flex;align-items:center;justify-content:center;z-index:99}
.lockbox{background:#161c2b;border:1px solid #334155;border-radius:12px;padding:18px;width:270px;text-align:center}
input{width:100%;padding:10px;border-radius:8px;border:1px solid #475569;background:#0f172a;color:#fff;font-size:18px;text-align:center;margin:8px 0}
</style></head><body>
<div id="lock"><div class="lockbox"><h3 style="margin:0 0 6px">Kocret Sequencer</h3><div style="font-size:12px;color:#94a3b8">Masukkan PIN 4 Digit</div><input id="pinIn" type="password" maxlength="4" inputmode="numeric"><button style="width:100%" class="on" onclick="unlock()">Buka Remote</button><div id="pinErr" style="color:#f87171;font-size:12px;margin-top:6px"></div></div></div>
<div class="bar"><b style="color:#fbbf24">Kocret Sequencer</b><span id="meta" style="font-size:12px;color:#94a3b8"></span><button class="red" style="margin-left:auto" onclick="cmd('panic')">PANIC</button></div>
<div class="card"><div class="bar"><button id="bPlay" onclick="cmd('play')">Play</button><button onclick="cmd('stop')">Stop</button><button id="bClick" onclick="cmd('click')">Click</button><button id="bGroove" onclick="cmd('groove')">Groove</button><button id="bLoop" onclick="cmd('loop')">Loop</button><button id="bSplit" onclick="cmd('split')">Out: Stereo</button></div></div>
<div class="card"><div style="font-size:11px;color:#94a3b8;margin-bottom:6px">GROOVE ARRANGER (11 BAR)</div><div class="grid">
<button data-v="intro" onclick="cmd('var','intro')">INTRO</button><button data-v="varA" onclick="cmd('var','varA')">VAR A</button><button data-v="varB" onclick="cmd('var','varB')">VAR B</button><button data-v="varC" onclick="cmd('var','varC')">VAR C</button><button data-v="varD" onclick="cmd('var','varD')">VAR D</button>
<button class="fill" data-v="fill1" onclick="cmd('var','fill1')">FILL 1</button><button class="fill" data-v="fill2" onclick="cmd('var','fill2')">FILL 2</button><button class="fill" data-v="fill3" onclick="cmd('var','fill3')">FILL 3</button><button class="fill" data-v="fill4" onclick="cmd('var','fill4')">FILL 4</button>
<button class="fill" data-v="break" onclick="cmd('var','break')">BREAK</button><button data-v="ending" onclick="cmd('var','ending')">ENDING</button>
</div></div>
<div class="card"><div style="font-size:11px;color:#94a3b8;margin-bottom:6px">PART LAGU</div><div id="secs" class="grid"></div></div>
<div class="card"><div style="font-size:11px;color:#94a3b8;margin-bottom:6px">LIRIK &amp; CHORD</div><pre id="lyr"></pre></div>
<script>
var PIN=localStorage.getItem('kocret_pin')||'';
function req(url,cb){var x=new XMLHttpRequest();x.open('GET',url,true);x.onreadystatechange=function(){if(x.readyState===4)cb(x.status,x.responseText);};x.send();}
function unlock(){var p=document.getElementById('pinIn').value;req('/api/auth?pin='+encodeURIComponent(p),function(st){if(st===200){PIN=p;localStorage.setItem('kocret_pin',p);document.getElementById('lock').style.display='none';poll();}else{document.getElementById('pinErr').innerText='PIN salah!';}});}
function cmd(a,v){req('/api/cmd?pin='+encodeURIComponent(PIN)+'&a='+encodeURIComponent(a)+'&v='+encodeURIComponent(v||''),function(st,txt){if(st===200)render(JSON.parse(txt));});}
function render(d){
 document.getElementById('meta').innerText=d.title+' • '+Math.round(d.bpm)+' BPM • '+d.playhead.toFixed(1)+'s';
 document.getElementById('bPlay').className=d.playing?'on':'';document.getElementById('bPlay').innerText=d.playing?'Pause':'Play';
 document.getElementById('bClick').className=d.click?'on':'';document.getElementById('bGroove').className=d.groove?'on':'';
 document.getElementById('bLoop').className=d.loop?'on':'';document.getElementById('bSplit').innerText=d.splitLabel;
 document.getElementById('lyr').innerText=d.lyrics||'';
 var btns=document.querySelectorAll('[data-v]');for(var i=0;i<btns.length;i++){var gv=btns[i].getAttribute('data-v');var isF=(gv==='fill1'||gv==='fill2'||gv==='fill3'||gv==='fill4'||gv==='break');btns[i].className=(gv===d.activeVar)?'on':(isF?'fill':'');}
 var sh='';for(var j=0;j<d.sections.length;j++){sh+='<button onclick="cmd(\'sec\','+j+')">'+d.sections[j].name+'</button>';}document.getElementById('secs').innerHTML=sh;
}
function poll(){if(!PIN)return;req('/api/state?pin='+encodeURIComponent(PIN),function(st,txt){if(st===200){document.getElementById('lock').style.display='none';render(JSON.parse(txt));}else if(st===401){document.getElementById('lock').style.display='flex';}});}
if(PIN)poll();setInterval(poll,800);
</script></body></html>"""
}
