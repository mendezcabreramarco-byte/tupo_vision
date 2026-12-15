package com.keonyrus.tupovision

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Updates the app from the repository's own releases, with no store and no cable: at start it asks
 * GitHub for the latest release, and when that build is newer than the one running, it downloads
 * the APK and installs it over this one. Needs "install unknown apps" granted to this app, and
 * every build signed with the same key. The user hears what happens; they may never see the screen.
 */
object Updater {
  private const val RELEASE_URL =
      "https://api.github.com/repos/mendezcabreramarco-byte/tupo_vision/releases/latest"
  private const val ASSET_NAME = "faro.apk"
  // How long to keep waiting for a running conversation to end before giving up on installing.
  private const val WAIT_ROUNDS = 60
  private const val WAIT_MS = 60_000L

  private val client: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()
  }

  @Volatile private var checking = false

  /** Safe to call at every start; it checks at most once per process. */
  fun checkInBackground(context: Context) {
    if (checking) return
    checking = true
    val app = context.applicationContext
    Thread({ runCatching { check(app) }.onFailure { Engine.log("Updater: ${it.message}") } }, "updater")
        .apply {
          isDaemon = true
          start()
        }
  }

  private fun check(app: Context) {
    val response =
        client
            .newCall(
                Request.Builder()
                    .url(RELEASE_URL)
                    .header("Accept", "application/vnd.github+json")
                    .build(),
            )
            .execute()
    val body = response.use { if (it.isSuccessful) it.body?.string() else null } ?: return
    val release = JSONObject(body)
    // The release title is "Faro build N" and N is also the APK's versionCode.
    val remote =
        Regex("build (\\d+)").find(release.optString("name"))?.groupValues?.get(1)?.toLongOrNull()
            ?: return
    val current = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    if (remote <= current) {
      Engine.log("Updater: running build $current, latest is $remote, nothing to do")
      return
    }
    var url: String? = null
    val assets = release.optJSONArray("assets")
    for (i in 0 until (assets?.length() ?: 0)) {
      val asset = assets!!.optJSONObject(i) ?: continue
      if (asset.optString("name") == ASSET_NAME) url = asset.optString("browser_download_url")
    }
    if (url.isNullOrEmpty()) return
    if (!app.packageManager.canRequestPackageInstalls()) {
      Engine.announce(
          "Hay una versión nueva de Faro, pero falta un permiso. En ajustes, permite a " +
              "Faro instalar aplicaciones.",
      )
      return
    }
    Engine.log("Updater: downloading build $remote")
    val apk = File(app.cacheDir, "update.apk")
    client.newCall(Request.Builder().url(url).build()).execute().use { download ->
      if (!download.isSuccessful) return
      val stream = download.body?.byteStream() ?: return
      apk.outputStream().use { out -> stream.copyTo(out) }
    }
    // Installing kills this process; never do it in the middle of a conversation.
    var rounds = 0
    while (Engine.state.value.running && rounds < WAIT_ROUNDS) {
      if (rounds == 0) Engine.log("Updater: build $remote ready, waiting for the conversation to end")
      rounds += 1
      Thread.sleep(WAIT_MS)
    }
    if (Engine.state.value.running) return
    Engine.announce("Hay una versión nueva de Faro. La instalo ahora.")
    // Let the sentence be heard before the installer stops the process.
    Thread.sleep(4000)
    // A conversation may have started during the sentence; never install under it.
    if (Engine.state.value.running) return
    install(app, apk)
  }

  private fun install(app: Context, apk: File) {
    val installer = app.packageManager.packageInstaller
    val params =
        PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
          setAppPackageName(app.packageName)
          if (Build.VERSION.SDK_INT >= 31) {
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
          }
        }
    val sessionId = installer.createSession(params)
    installer.openSession(sessionId).use { session ->
      session.openWrite(ASSET_NAME, 0, apk.length()).use { out ->
        apk.inputStream().use { it.copyTo(out) }
        session.fsync(out)
      }
      val intent =
          PendingIntent.getBroadcast(
              app,
              sessionId,
              Intent(app, UpdateReceiver::class.java),
              PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
          )
      session.commit(intent.intentSender)
    }
  }
}

/** Hears back from the installer; Android may ask for one confirmation the first time. */
class UpdateReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
      PackageInstaller.STATUS_PENDING_USER_ACTION -> {
        val confirm: Intent? =
            if (Build.VERSION.SDK_INT >= 33) {
              intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
              @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
        if (confirm != null) {
          Engine.announce("Confirma la instalación en la pantalla del móvil.")
          context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
      }
      PackageInstaller.STATUS_SUCCESS -> Unit // The process is replaced; nothing to say here.
      else -> {
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Engine.announce("La actualización no se pudo instalar.")
        Engine.log("Updater: install failed: $message")
      }
    }
  }
}

/** Runs once after an update has been installed, in the new version's first process. */
class UpdatedReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
    val version = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    Engine.announce("Faro actualizada a la versión $version.")
  }
}
