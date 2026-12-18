package com.keonyrus.tupovision

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
 * Updates the app from the repository's own releases, with no store and no cable: it asks GitHub
 * for the latest release when the process starts, every few hours while it lives and when the app
 * is opened, and when that build is newer than the one running, it downloads the APK and installs
 * it over this one. Needs "install unknown apps" granted to this app, and every build signed with
 * the same key. The user hears what happens; they may never see the screen.
 */
object Updater {
  private const val RELEASE_URL =
      "https://api.github.com/repos/mendezcabreramarco-byte/tupo_vision/releases/latest"
  private const val ASSET_NAME = "faro.apk"
  // How long to keep waiting for a running conversation to end before giving up on installing.
  private const val WAIT_ROUNDS = 60
  private const val WAIT_MS = 60_000L
  // A process that lives for days looks again this often, so an update is never missed.
  private const val CHECK_EVERY_MS = 6L * 60L * 60L * 1000L
  // Opening the app also looks, but at most once an hour.
  private const val MIN_GAP_MS = 60L * 60L * 1000L
  // A confirmation the user has not given is asked for again only after this long.
  private const val RETRY_CONFIRM_MS = 24L * 60L * 60L * 1000L

  const val CHANNEL_ID = "updates"
  const val NOTIFICATION_ID = 1002

  private val client: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()
  }

  @Volatile private var started = false
  @Volatile private var busy = false
  @Volatile private var lastCheckAt = 0L
  @Volatile private var downloadedBuild = 0L
  @Volatile private var permissionAnnouncedBuild = 0L
  @Volatile private var awaitingBuild = 0L
  @Volatile private var awaitingSince = 0L

  /** Safe to call at every start: the checking loop is started once per process. */
  fun checkInBackground(context: Context) {
    if (started) return
    started = true
    val app = context.applicationContext
    Thread(
            {
              while (true) {
                runCheck(app)
                try {
                  Thread.sleep(CHECK_EVERY_MS)
                } catch (e: InterruptedException) {
                  break
                }
              }
            },
            "updater",
        )
        .apply {
          isDaemon = true
          start()
        }
  }

  /** Looks now, because the app was just opened; skipped when it looked less than an hour ago. */
  fun checkSoon(context: Context) {
    if (busy || System.currentTimeMillis() - lastCheckAt < MIN_GAP_MS) return
    val app = context.applicationContext
    Thread({ runCheck(app) }, "updater-now").apply {
      isDaemon = true
      start()
    }
  }

  /** The installer refused the update; the next check may try again. */
  fun markInstallFailed() {
    awaitingBuild = 0L
  }

  private fun runCheck(app: Context) {
    synchronized(this) {
      if (busy) return
      busy = true
    }
    try {
      lastCheckAt = System.currentTimeMillis()
      check(app)
    } catch (e: Exception) {
      Engine.log("Updater: ${e.message}")
    } finally {
      busy = false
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
    // The user was already asked to confirm this build: do not pile up sessions and notices.
    if (remote == awaitingBuild && System.currentTimeMillis() - awaitingSince < RETRY_CONFIRM_MS) {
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
      // Said once per build, not every few hours.
      if (permissionAnnouncedBuild != remote) {
        permissionAnnouncedBuild = remote
        Engine.announce(
            "Hay una versión nueva de Faro, pero falta un permiso. En ajustes, permite a " +
                "Faro instalar aplicaciones.",
        )
      }
      return
    }
    val apk = File(app.cacheDir, "update.apk")
    if (downloadedBuild != remote || !apk.exists()) {
      Engine.log("Updater: downloading build $remote")
      val part = File(app.cacheDir, "update.apk.part")
      var complete = false
      client.newCall(Request.Builder().url(url).build()).execute().use { download ->
        val stream = download.body?.byteStream()
        if (download.isSuccessful && stream != null) {
          part.outputStream().use { out -> stream.copyTo(out) }
          complete = part.renameTo(apk)
        }
      }
      if (!complete) return
      downloadedBuild = remote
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
    awaitingBuild = remote
    awaitingSince = System.currentTimeMillis()
    install(app, apk)
  }

  private fun install(app: Context, apk: File) {
    val installer = app.packageManager.packageInstaller
    // Sessions left over from an unanswered confirmation would only get in the way.
    installer.mySessions.forEach { info -> runCatching { installer.abandonSession(info.sessionId) } }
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

/**
 * Hears back from the installer. Without silent-update rights, or on the first update after a
 * manual install, Android asks the user to confirm; from the background it drops the screen
 * without a word, so the same confirmation is also left in a notification.
 */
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
          confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          notifyConfirmation(context, confirm)
          Engine.announce(
              "Hay una actualización de Faro lista. Desbloquea el móvil y confírmala en la " +
                  "notificación.",
          )
          runCatching { context.startActivity(confirm) }
        }
      }
      PackageInstaller.STATUS_SUCCESS -> Unit // The process is replaced; nothing to say here.
      else -> {
        Updater.markInstallFailed()
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Engine.announce("La actualización no se pudo instalar.")
        Engine.log("Updater: install failed: $message")
      }
    }
  }

  private fun notifyConfirmation(context: Context, confirm: Intent) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(
            Updater.CHANNEL_ID,
            "Actualizaciones",
            NotificationManager.IMPORTANCE_HIGH,
        ),
    )
    val tap =
        PendingIntent.getActivity(
            context,
            0,
            confirm,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    manager.notify(
        Updater.NOTIFICATION_ID,
        Notification.Builder(context, Updater.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Actualización de Faro lista")
            .setContentText("Toca para confirmar la instalación")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build(),
    )
  }
}

/** Runs once after an update has been installed, in the new version's first process. */
class UpdatedReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
    context.getSystemService(NotificationManager::class.java).cancel(Updater.NOTIFICATION_ID)
    val version = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    Engine.announce("Faro actualizada a la versión $version.")
  }
}
