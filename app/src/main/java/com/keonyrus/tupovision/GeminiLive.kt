package com.keonyrus.tupovision

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/**
 * One connection to the Gemini Live API: microphone audio and camera frames go up, the model's
 * voice comes down, all over a single WebSocket. The model hears and speaks by itself, so there is
 * no separate speech recognition or synthesis and the user can interrupt it by talking.
 *
 * Wire format follows https://ai.google.dev/api/live. A connection lives for about ten minutes;
 * the owner reconnects with the resumption handle to keep the conversation.
 *
 * Callbacks arrive on background threads.
 */
class GeminiLive(
    private val apiKey: String,
    private val instructions: String,
    private val resumeHandle: String?,
    /** False sends only the fields every Live model accepts, as a fallback when setup is refused. */
    private val fullSetup: Boolean,
    /** When false the microphone is silenced while the model speaks, for setups with echo. */
    private val bargeIn: Boolean,
    private val inputDevice: AudioDeviceInfo?,
    private val callAudio: Boolean,
    private val frameSource: () -> ByteArray?,
    /** Every this many ms the model is asked to speak up about anything new; 0 turns it off. */
    guideIntervalMs: Long = 0L,
    /** Runs a tool the model asks for (the notebook); null turns tools off. */
    private val toolHandler: ((String, JSONObject) -> JSONObject)? = null,
    private val events: Events,
) {
  interface Events {
    fun onReady()

    fun onUserText(delta: String)

    fun onModelText(delta: String)

    fun onModelSpeaking(speaking: Boolean)

    fun onTurnComplete()

    fun onResumeHandle(handle: String)

    fun onGoAway()

    fun onFrameSent(jpeg: ByteArray)

    fun onClosed(reason: String, wasReady: Boolean)

    fun onLog(message: String)
  }

  companion object {
    const val MODEL = "gemini-3.8-live"
    private const val URL =
        "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private const val MIC_RATE = 16000
    private const val VOICE_RATE = 24000
    // 40 ms of 16-bit mono audio per message.
    private const val MIC_CHUNK_BYTES = MIC_RATE / 25 * 2
    // While the model is talking, only a voice this loud (16-bit RMS) for this long may cut it
    // off: the wearer's mouth is next to the glasses' microphone, people around are not.
    private const val BARGE_IN_LEVEL = 1500.0
    private const val BARGE_IN_HOLD_MS = 240L
    // The chunks heard while deciding are sent once the gate opens, so the first word survives.
    private const val BARGE_IN_LOOKBACK = 8
    // The API takes at most one video frame per second.
    private const val FRAME_INTERVAL_MS = 1000L
    private const val PREVIEW_EVERY = 5
    private const val GUIDE_NUDGE =
        "[AUTO] Automatic check, the user did not speak. Look at the newest picture. Only if " +
            "something NEW and important has appeared since your last message, such as a " +
            "traffic light or crossing, steps, a curb, an obstacle, a vehicle, a person coming " +
            "close, an information board, or a sign with text, say it now in one or two short " +
            "sentences, starting with the most urgent thing. If there is nothing new and " +
            "important, say nothing at all and make no sound."

    private val client: OkHttpClient by lazy {
      OkHttpClient.Builder()
          .connectTimeout(15, TimeUnit.SECONDS)
          .readTimeout(0, TimeUnit.MILLISECONDS)
          // A heartbeat, so a connection that died silently is noticed and rebuilt.
          .pingInterval(15, TimeUnit.SECONDS)
          .build()
    }
  }

  @Volatile private var socket: WebSocket? = null
  @Volatile private var ready = false
  @Volatile private var stopped = false
  @Volatile private var closedReported = false

  /** True while the session is open and usable. False means a tap should repair, not stop. */
  val isAlive: Boolean
    get() = ready && !stopped

  private val voiceQueue = LinkedBlockingQueue<ByteArray>()
  @Volatile private var track: AudioTrack? = null
  @Volatile private var speaking = false
  // Bumped on every interruption so the player drops the chunk it is in the middle of.
  @Volatile private var playbackEpoch = 0

  // How long between automatic looks at the camera. Zero means guide mode is off. It can change
  // while the conversation is running, because the user may ask for it by voice.
  @Volatile private var guideInterval = guideIntervalMs

  private val threads = CopyOnWriteArrayList<Thread>()

  fun start() {
    val request = Request.Builder().url("$URL?key=$apiKey").build()
    socket = client.newWebSocket(request, listener)
    threads += thread("gemini-mic") { micLoop() }
    threads += thread("gemini-voice") { voiceLoop() }
    threads += thread("gemini-video") { videoLoop() }
    threads += thread("gemini-guide") { guideLoop() }
  }

  /** Safe to call from any thread, more than once. No [Events.onClosed] follows a stop. */
  fun stop() {
    if (stopped) return
    stopped = true
    closedReported = true
    ready = false
    runCatching { socket?.close(1000, "bye") }
    voiceQueue.clear()
    runCatching { track?.pause() }
    threads.forEach { it.interrupt() }
  }

  /** Loudness of one chunk of 16-bit little-endian audio, as root mean square. */
  private fun loudness(data: ByteArray, length: Int): Double {
    var sum = 0.0
    var i = 0
    while (i + 1 < length) {
      val sample = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toInt()
      sum += sample.toDouble() * sample.toDouble()
      i += 2
    }
    val count = length / 2
    return if (count == 0) 0.0 else Math.sqrt(sum / count)
  }

  private fun thread(name: String, body: () -> Unit): Thread =
      Thread(
              {
                try {
                  body()
                } catch (e: InterruptedException) {
                  // stop() was called
                } catch (e: Exception) {
                  events.onLog("$name: ${e.javaClass.simpleName}: ${e.message}")
                }
              },
              name,
          )
          .apply {
            isDaemon = true
            start()
          }

  // ---- socket ----

  private val listener =
      object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          webSocket.send(setupMessage())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
          handle(text)
        }

        // The server sends its JSON in binary frames.
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
          handle(bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          webSocket.close(1000, null)
          reportClosed("code $code" + if (reason.isNotEmpty()) ": $reason" else "")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          reportClosed("code $code" + if (reason.isNotEmpty()) ": $reason" else "")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          val http = response?.let { "HTTP ${it.code} " }.orEmpty()
          reportClosed(http + (t.message ?: t.javaClass.simpleName))
        }
      }

  private fun reportClosed(reason: String) {
    if (closedReported) return
    closedReported = true
    val wasReady = ready
    ready = false
    stopped = true
    voiceQueue.clear()
    threads.forEach { it.interrupt() }
    events.onClosed(reason, wasReady)
  }

  private fun setupMessage(): String {
    val setup =
        JSONObject()
            .put("model", "models/$MODEL")
            .put(
                "generationConfig",
                JSONObject().put("responseModalities", JSONArray().put("AUDIO")),
            )
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instructions))),
            )
    if (fullSetup) {
      setup
          .put("inputAudioTranscription", JSONObject())
          .put("outputAudioTranscription", JSONObject())
          // Without compression a session with video ends after two minutes.
          .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
          .put(
              "sessionResumption",
              if (resumeHandle != null) JSONObject().put("handle", resumeHandle) else JSONObject(),
          )
          // Street noise and other people's voices should not count as the user talking, and a
          // pause in the middle of a sentence should not end the turn.
          .put(
              "realtimeInputConfig",
              JSONObject()
                  .put(
                      "automaticActivityDetection",
                      JSONObject()
                          .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                          .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                          .put("prefixPaddingMs", 400)
                          .put("silenceDurationMs", 900),
                  ),
          )
    }
    if (fullSetup && toolHandler != null) {
      setup.put(
          "tools",
          JSONArray().put(JSONObject().put("functionDeclarations", Tools.declarations)),
      )
    }
    return JSONObject().put("setup", setup).toString()
  }

  private fun handle(text: String) {
    val message = runCatching { JSONObject(text) }.getOrNull() ?: return
    if (message.has("setupComplete")) {
      ready = true
      events.onReady()
      return
    }
    val content = message.optJSONObject("serverContent")
    if (content != null) {
      if (content.optBoolean("interrupted")) interruptPlayback()
      val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
      if (parts != null) {
        for (i in 0 until parts.length()) {
          val data = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data")
          if (!data.isNullOrEmpty()) voiceQueue.offer(Base64.decode(data, Base64.DEFAULT))
        }
      }
      val heard = content.optJSONObject("inputTranscription")?.optString("text")
      if (!heard.isNullOrEmpty()) events.onUserText(heard)
      val said = content.optJSONObject("outputTranscription")?.optString("text")
      if (!said.isNullOrEmpty()) events.onModelText(said)
      if (content.optBoolean("turnComplete")) events.onTurnComplete()
    }
    val calls = message.optJSONObject("toolCall")?.optJSONArray("functionCalls")
    if (calls != null && toolHandler != null) {
      // A tool may look something up on the network. This method runs on the thread that reads
      // the socket, and the user's voice comes in on that same thread, so the work goes to a
      // thread of its own or the conversation would go deaf while it waits.
      thread("gemini-tool") {
        val responses = JSONArray()
        for (i in 0 until calls.length()) {
          val call = calls.optJSONObject(i) ?: continue
          val name = call.optString("name")
          val result =
              try {
                toolHandler.invoke(name, call.optJSONObject("args") ?: JSONObject())
              } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "failed")
              }
          responses.put(
              JSONObject()
                  .put("id", call.optString("id"))
                  .put("name", name)
                  .put("response", result),
          )
        }
        if (!stopped) {
          val reply =
              JSONObject()
                  .put("toolResponse", JSONObject().put("functionResponses", responses))
                  .toString()
          socket?.send(reply)
        }
      }
    }
    val resumption = message.optJSONObject("sessionResumptionUpdate")
    if (resumption != null) {
      val handle = resumption.optString("newHandle")
      if (resumption.optBoolean("resumable") && handle.isNotEmpty()) events.onResumeHandle(handle)
    }
    if (message.has("goAway")) events.onGoAway()
  }

  // ---- microphone up ----

  @SuppressLint("MissingPermission")
  private fun micLoop() {
    val minSize =
        AudioRecord.getMinBufferSize(
            MIC_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
    if (minSize <= 0) {
      events.onLog("The microphone does not support 16 kHz")
      return
    }
    // The call-audio source is the one Android runs echo cancellation on, which is what lets the
    // model keep listening while it talks.
    val record =
        AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MIC_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minSize, MIC_CHUNK_BYTES * 4),
        )
    if (record.state != AudioRecord.STATE_INITIALIZED) {
      record.release()
      events.onLog("Could not open the microphone")
      return
    }
    var echoCanceler: AcousticEchoCanceler? = null
    var noiseSuppressor: NoiseSuppressor? = null
    try {
      if (inputDevice != null) record.setPreferredDevice(inputDevice)
      if (AcousticEchoCanceler.isAvailable()) {
        echoCanceler =
            AcousticEchoCanceler.create(record.audioSessionId)?.also { it.setEnabled(true) }
      }
      if (NoiseSuppressor.isAvailable()) {
        noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.also { it.setEnabled(true) }
      }
      record.startRecording()
      val routedTo = record.routedDevice?.productName ?: "unknown"
      events.onLog("Microphone: $routedTo")

      val chunk = ByteArray(MIC_CHUNK_BYTES)
      val silence = ByteArray(MIC_CHUNK_BYTES)
      val head = "{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=$MIC_RATE\",\"data\":\""
      val recent = ArrayDeque<ByteArray>()
      var loudSince = 0L
      var interrupting = false
      fun send(data: ByteArray, length: Int) {
        val payload = Base64.encodeToString(data, 0, length, Base64.NO_WRAP)
        socket?.send("$head$payload\"}}}")
      }
      while (!stopped) {
        val read = record.read(chunk, 0, chunk.size)
        if (read < 0) break
        if (read == 0 || !ready) continue
        if (!speaking) {
          // The model is quiet: everything goes up, so a soft voice over Bluetooth is heard.
          recent.clear()
          loudSince = 0L
          interrupting = false
          send(chunk, read)
          continue
        }
        if (!bargeIn) {
          send(silence, read)
          continue
        }
        if (interrupting) {
          send(chunk, read)
          continue
        }
        // The model is talking. Voices around the user must not cut it off: hold the audio back
        // until a loud voice has lasted a moment, then send it together with what came before.
        recent.addLast(chunk.copyOf(read))
        while (recent.size > BARGE_IN_LOOKBACK) recent.removeFirst()
        val now = System.currentTimeMillis()
        if (loudness(chunk, read) >= BARGE_IN_LEVEL) {
          if (loudSince == 0L) loudSince = now
        } else {
          loudSince = 0L
        }
        if (loudSince != 0L && now - loudSince >= BARGE_IN_HOLD_MS) {
          interrupting = true
          recent.forEach { send(it, it.size) }
          recent.clear()
        } else {
          send(silence, read)
        }
      }
    } finally {
      runCatching { record.stop() }
      runCatching { echoCanceler?.release() }
      runCatching { noiseSuppressor?.release() }
      record.release()
    }
  }

  // ---- model voice down ----

  private fun voiceLoop() {
    val minSize =
        AudioTrack.getMinBufferSize(
            VOICE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
    if (minSize <= 0) {
      events.onLog("The speaker does not support 24 kHz")
      return
    }
    val usage =
        if (callAudio) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT
    val player =
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(VOICE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            // About 200 ms: small enough that an interruption cuts the voice off quickly.
            .setBufferSizeInBytes(maxOf(minSize, VOICE_RATE * 2 / 5))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    if (player.state != AudioTrack.STATE_INITIALIZED) {
      player.release()
      events.onLog("Could not open the speaker")
      return
    }
    track = player
    try {
      player.play()
      while (!stopped) {
        val chunk = voiceQueue.poll(250, TimeUnit.MILLISECONDS)
        if (chunk == null) {
          if (speaking) {
            speaking = false
            events.onModelSpeaking(false)
          }
          continue
        }
        if (!speaking) {
          speaking = true
          events.onModelSpeaking(true)
        }
        val epoch = playbackEpoch
        var offset = 0
        while (offset < chunk.size && !stopped && epoch == playbackEpoch) {
          val written = player.write(chunk, offset, chunk.size - offset)
          if (written <= 0) break
          offset += written
        }
      }
    } finally {
      track = null
      runCatching { player.stop() }
      player.release()
    }
  }

  /** The user started talking over the model: drop everything not yet played. */
  private fun interruptPlayback() {
    playbackEpoch += 1
    voiceQueue.clear()
    val player = track ?: return
    runCatching {
      player.pause()
      player.flush()
      player.play()
    }
  }

  // ---- camera up ----

  /** Asks the model to tell the user something right now. */
  fun say(text: String) {
    if (!ready) return
    val message =
        JSONObject()
            .put(
                "realtimeInput",
                JSONObject()
                    .put(
                        "text",
                        "[AUTO] Tell the user right now, in one or two short sentences and in " +
                            "their language: " + text,
                    ),
            )
            .toString()
    socket?.send(message)
  }

  /** Hands the model background knowledge, such as the current street, without making it talk. */
  fun context(text: String) {
    if (!ready) return
    val message =
        JSONObject()
            .put(
                "realtimeInput",
                JSONObject()
                    .put(
                        "text",
                        "[AUTO] Background information from the phone, not from the user. Do " +
                            "not answer this message and make no sound; just remember it: " + text,
                    ),
            )
            .toString()
    socket?.send(message)
  }

  /** Says a line that is already written in the user's language, such as a turn. */
  fun sayExact(text: String) {
    if (!ready) return
    val message =
        JSONObject()
            .put(
                "realtimeInput",
                JSONObject()
                    .put(
                        "text",
                        "[AUTO] Say this to the user right now, word for word, adding " +
                            "nothing and leaving nothing out: " + text,
                    ),
            )
            .toString()
    socket?.send(message)
  }

  /** Turns guide mode on with a wait between looks, or off with zero. */
  fun setGuideInterval(ms: Long) {
    guideInterval = ms
  }

  private fun guideLoop() {
    while (!stopped) {
      val wait = guideInterval
      if (wait <= 0L) {
        // Guide mode is off; wake up now and then in case the user turns it on.
        Thread.sleep(1000L)
        continue
      }
      Thread.sleep(wait)
      if (!ready || speaking || guideInterval <= 0L || Frames.count == 0L) continue
      val message =
          JSONObject().put("realtimeInput", JSONObject().put("text", GUIDE_NUDGE)).toString()
      socket?.send(message)
    }
  }

  private fun videoLoop() {
    val head = "{\"realtimeInput\":{\"video\":{\"mimeType\":\"image/jpeg\",\"data\":\""
    var lastFrame = -1L
    var sent = 0
    var misses = 0
    while (!stopped) {
      Thread.sleep(FRAME_INTERVAL_MS)
      if (!ready) continue
      // Nothing new from the glasses, nothing to send.
      val current = Frames.count
      if (current == lastFrame) {
        misses += 1
        if (misses == 8 && sent == 0) events.onLog("No video from the glasses yet, the model cannot see")
        continue
      }
      val jpeg = frameSource()
      if (jpeg == null) {
        misses += 1
        if (misses == 5 && sent == 0) {
          events.onLog("Frames arrive in a layout the app cannot read (${Frames.info}), the model cannot see")
        }
        continue
      }
      lastFrame = current
      socket?.send(head + Base64.encodeToString(jpeg, Base64.NO_WRAP) + "\"}}}")
      if (sent % PREVIEW_EVERY == 0) events.onFrameSent(jpeg)
      sent += 1
    }
  }
}
