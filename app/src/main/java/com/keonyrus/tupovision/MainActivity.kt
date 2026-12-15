package com.keonyrus.tupovision

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.voiceinvocations.isVoiceInvocationsIntent
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Accent = Color(0xFF19C37D)
private val Warning = Color(0xFFFFB454)

class MainActivity : ComponentActivity() {

  private val androidPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { Engine.refreshEnvironment() }

  private val startPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { _ ->
        Engine.start(::requestWearablesPermission)
      }

  // Camera access on the glasses is granted in the Meta AI app, which this launcher opens.
  private val permissionMutex = Mutex()
  private var permissionContinuation: CancellableContinuation<PermissionStatus>? = null
  private val wearablesPermission =
      registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        val status = result.getOrDefault(PermissionStatus.Denied)
        permissionContinuation?.resume(status)
        permissionContinuation = null
      }

  private suspend fun requestWearablesPermission(permission: Permission): PermissionStatus =
      permissionMutex.withLock {
        suspendCancellableCoroutine { continuation ->
          permissionContinuation = continuation
          continuation.invokeOnCancellation { permissionContinuation = null }
          wearablesPermission.launch(permission)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    noteVoiceInvocation(intent)
    enableEdgeToEdge()
    setContent {
      val state by Engine.state.collectAsStateWithLifecycle()
      MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Color.Black)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
          Screen(
              state = state,
              onGrantPermissions = ::requestAndroidPermissions,
              onInstallMetaAi = ::openMetaAiInStore,
              onRegister = { Engine.register(this) },
              onUnregister = { Engine.unregister(this) },
              onSignIn = { Engine.signIn(this) },
              onStart = {
                val wanted = ArrayList<String>()
                if (Engine.state.value.phoneCamera) wanted.add(Manifest.permission.CAMERA)
                wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
                wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                val missing =
                    wanted.filter {
                      checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    }
                if (missing.isEmpty()) {
                  Engine.start(::requestWearablesPermission)
                } else {
                  startPermissions.launch(missing.toTypedArray())
                }
              },
              onCopyLog = ::copyLog,
              onNotificationAccess = ::openNotificationAccess,
          )
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    Engine.refreshEnvironment()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    noteVoiceInvocation(intent)
  }

  /**
   * Meta AI opened or brought the app forward for "Hey Meta, start …". The invocation itself
   * arrives on the SDK's stream; this only makes sure that stream is open.
   */
  private fun noteVoiceInvocation(intent: Intent?) {
    if (intent != null && isVoiceInvocationsIntent(intent)) {
      Engine.log("Hey Meta opened the app")
      Engine.refreshEnvironment()
    }
  }

  private fun requestAndroidPermissions() {
    val wanted = ArrayList<String>()
    wanted.addAll(Engine.REQUIRED_PERMISSIONS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      wanted.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    androidPermissions.launch(wanted.toTypedArray())
  }

  private fun openMetaAiInStore() {
    val page = "details?id=com.facebook.stella"
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://$page")))
    } catch (e: Exception) {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/$page")))
    }
  }

  private fun openNotificationAccess() {
    runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
  }

  private fun copyLog() {
    val clipboard = getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText("Tupo Vision log", Engine.logText()))
  }
}

@Composable
private fun Screen(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
    onSignIn: () -> Unit,
    onStart: () -> Unit,
    onCopyLog: () -> Unit,
    onNotificationAccess: () -> Unit,
) {
  Column(
      modifier =
          Modifier.fillMaxSize()
              .safeDrawingPadding()
              .verticalScroll(rememberScrollState())
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("Tupo Vision", style = MaterialTheme.typography.headlineSmall)

    val error = state.error
    if (error != null) {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(error, color = Warning)
          TextButton(onClick = { Engine.clearError() }) { Text("Cerrar") }
        }
      }
    }

    ConversationSection(state, onStart)
    GlassesSection(state, onGrantPermissions, onInstallMetaAi, onRegister, onUnregister)
    AssistantSection(state)
    if (!state.liveMode) ChatGptSection(state, onSignIn)
    SettingsSection(state, onNotificationAccess)
    LogSection(state, onCopyLog)
  }
}

@Composable
private fun ConversationSection(state: UiState, onStart: () -> Unit) {
  val assistantReady = if (state.liveMode) state.geminiKeySet else state.signedIn
  val ready = assistantReady && (state.phoneCamera || state.registered) && state.permissionsGranted
  Section("Conversación") {
    Button(
        onClick = { if (state.running) Engine.stop() else onStart() },
        enabled = state.running || ready,
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
      Text(if (state.running) "Parar" else "Empezar conversación")
    }
    if (!ready && !state.running) {
      Text(
          "Completa antes los pasos de abajo: permisos, vincular las gafas y " +
              if (state.liveMode) "una clave de Gemini." else "entrar en ChatGPT.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    Text(state.phase.label, style = MaterialTheme.typography.titleMedium, color = Accent)
    if (state.partial.isNotEmpty()) Text("… ${state.partial}")
    if (state.question.isNotEmpty()) Text("Tú: ${state.question}")
    if (state.answer.isNotEmpty()) {
      Text((if (state.liveMode) "Gemini: " else "GPT: ") + state.answer)
    }
    val latency = state.latencyMs
    if (latency != null) {
      Text(
          "Tiempo hasta el primer sonido: %.1f s".format(latency / 1000.0),
          style = MaterialTheme.typography.bodySmall,
      )
    }
    val frame = state.frame
    if (frame != null) {
      Text(
          if (state.liveMode) "Lo que ve ahora mismo:" else "Imagen enviada con la pregunta:",
          style = MaterialTheme.typography.bodySmall,
      )
      Image(
          bitmap = frame.asImageBitmap(),
          contentDescription = "Imagen de la cámara de las gafas",
          modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
          contentScale = ContentScale.Fit,
      )
    }
    if (state.running) {
      Text(
          "Sesión: ${state.sessionState} · vídeo: ${state.streamState} · " +
              "imagen: ${state.frameInfo}",
          style = MaterialTheme.typography.bodySmall,
      )
      Text(
          "Un toque en la patilla de las gafas pausa; otro toque continúa.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun GlassesSection(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
) {
  Section("1. Gafas") {
    StatusLine(state.permissionsGranted, "Permisos: Bluetooth y micrófono")
    if (!state.permissionsGranted) {
      OutlinedButton(onClick = onGrantPermissions) { Text("Dar permisos") }
    }
    StatusLine(state.metaInstalled, "App Meta AI instalada")
    if (!state.metaInstalled) {
      OutlinedButton(onClick = onInstallMetaAi) { Text("Abrir Meta AI en Google Play") }
    }
    Text(
        "Activa antes el Modo desarrollador en Meta AI, con las gafas puestas y " +
            "conectadas: Ajustes → Información de la app, toca cinco veces la versión, " +
            "activa el Modo desarrollador y pulsa Activar. En esa misma pantalla pulsa " +
            "Instalar junto a Device Access Toolkit si no lo está. Si Meta AI dice que hay " +
            "un error al abrir el enlace, el Modo desarrollador está apagado: apágalo y " +
            "enciéndelo otra vez, reinicia Meta AI y vuelve a vincular.",
        style = MaterialTheme.typography.bodySmall,
    )
    StatusLine(state.registered, "App vinculada a las gafas (${state.registration})")
    if (state.registered) {
      StatusLine(state.hasActiveDevice, "Gafas conectadas (dispositivos: ${state.deviceCount})")
      TextButton(onClick = onUnregister) { Text("Desvincular") }
    } else {
      OutlinedButton(onClick = onRegister, enabled = state.permissionsGranted) {
        Text("Vincular gafas con Meta AI")
      }
    }
  }
}

@Composable
private fun AssistantSection(state: UiState) {
  Section("2. Asistente") {
    SettingSwitch(
        title = "Voz en directo (Gemini Live)",
        subtitle =
            "Escucha y habla por sí solo, puedes interrumpirle y ve la cámara todo el " +
                "rato. Necesita una clave de Gemini. Apagado: GPT con tu plan de ChatGPT.",
        checked = state.liveMode,
        enabled = !state.running,
        onChange = { Engine.setLiveMode(it) },
    )
    if (state.liveMode) {
      StatusLine(state.geminiKeySet, "Clave de Gemini guardada en este móvil")
      if (state.geminiKeySet) {
        TextButton(onClick = { Engine.clearGeminiKey() }) { Text("Borrar clave") }
      } else {
        var draft by remember { mutableStateOf("") }
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text("Clave de aistudio.google.com") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            // A password field keeps the key out of keyboard suggestions and learning.
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
              Engine.setGeminiKey(draft)
              draft = ""
            },
            enabled = draft.isNotBlank(),
        ) {
          Text("Guardar clave")
        }
        Text(
            "La clave se guarda cifrada solo en este móvil y solo se envía a Google.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
    }
  }
}

@Composable
private fun ChatGptSection(state: UiState, onSignIn: () -> Unit) {
  Section("ChatGPT") {
    StatusLine(state.signedIn, "Plan de ChatGPT conectado")
    if (state.signedIn) {
      var expanded by remember { mutableStateOf(false) }
      Box {
        OutlinedButton(onClick = { expanded = true }) { Text("Modelo: ${state.model}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
          state.models.forEach { id ->
            DropdownMenuItem(
                text = { Text(id) },
                onClick = {
                  Engine.setModel(id)
                  expanded = false
                },
            )
          }
        }
      }
      Text(
          "Las peticiones cuentan en los límites de tu plan. Uso por app: chatgpt.com/settings/usage",
          style = MaterialTheme.typography.bodySmall,
      )
      TextButton(onClick = { Engine.signOut() }) { Text("Cerrar sesión") }
    } else {
      Button(onClick = onSignIn) { Text("Continuar con ChatGPT") }
      if (state.loginInProgress) {
        Text(
            "Esperando a que entres en el navegador. Si cerraste la pestaña, pulsa otra vez.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
      Text(
          "Necesita un plan Go, Plus o Pro. En la pantalla de acceso, permite que la app use tu plan.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun SettingsSection(state: UiState, onNotificationAccess: () -> Unit) {
  Section("Ajustes") {
    Text(
        "Cámbialos con la conversación parada; se aplican al empezar la siguiente.",
        style = MaterialTheme.typography.bodySmall,
    )
    SettingSwitch(
        title = "Modo en espera (experimental)",
        subtitle =
            "Empezar y parar desde las gafas. En Meta AI, asigna Mantener pulsado a " +
                "Música. Cuando la app de música empiece a sonar con el móvil bloqueado o " +
                "con la pantalla apagada, esta app la para y arranca o detiene la " +
                "conversación. La música que pongas tú con el móvil en la mano, o que suene " +
                "en el coche u otros auriculares, se deja en paz. Actívalo con las gafas " +
                "puestas." +
                if (state.standbyAudio.isNotEmpty()) "\nSiguiendo a: ${state.standbyAudio}" else "",
        checked = state.standby,
        enabled = true,
        onChange = { Engine.setStandby(it) },
    )
    if (!state.mediaAccess) {
      OutlinedButton(onClick = onNotificationAccess) { Text("Dar acceso a notificaciones") }
      Text(
          "Android solo deja ver qué app de música está sonando con este acceso. Tupo " +
              "Vision no lee ninguna notificación. Si el interruptor aparece en gris, abre " +
              "Ajustes de Android → Apps → Tupo Vision → ⋮ → Permitir ajustes restringidos.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    OutlinedTextField(
        value = state.triggerPackage,
        onValueChange = { Engine.setTriggerPackage(it.trim()) },
        label = { Text("App de música del modo en espera (paquete)") },
        supportingText = { Text("Spotify es com.spotify.music. Cámbialo con el modo en espera apagado.") },
        singleLine = true,
        enabled = !state.standby,
        modifier = Modifier.fillMaxWidth(),
    )
    SettingSwitch(
        title = "Micrófono de las gafas",
        subtitle = "Apágalo si las gafas oyen peor que el móvil. Entonces escucha el móvil.",
        checked = state.glassesMic,
        enabled = !state.running,
        onChange = { Engine.setGlassesMic(it) },
    )
    SettingSwitch(
        title = "Interrumpir con la voz",
        subtitle =
            "Solo con voz en directo. Apágalo si se corta a sí mismo: " +
                "entonces deja de escuchar mientras habla.",
        checked = state.bargeIn,
        enabled = !state.running,
        onChange = { Engine.setBargeIn(it) },
    )
    SettingSwitch(
        title = "Modo guía",
        subtitle =
            "Solo con voz en directo. Habla por sí solo cuando aparece algo nuevo e " +
                "importante, como un paso de peatones, escalones, un obstáculo o un cartel " +
                "con texto, y calla el resto del tiempo. Puede fallar o llegar tarde: no te " +
                "fíes solo de él.",
        checked = state.guideMode,
        enabled = !state.running,
        onChange = { Engine.setGuideMode(it) },
    )
    SettingSwitch(
        title = "Usar la cámara del móvil en vez de la de las gafas",
        subtitle =
            "Úsalo si falla la conexión con las gafas. Lleva el móvil en el pecho con la " +
                "cámara hacia delante y deja la app abierta con la pantalla encendida. Las " +
                "gafas pueden seguir siendo el micrófono y el altavoz.",
        checked = state.phoneCamera,
        enabled = !state.running,
        onChange = { Engine.setPhoneCamera(it) },
    )
    SettingSwitch(
        title = "Foto en vez de imagen de vídeo",
        subtitle = "Solo en modo ChatGPT. Más nítido para la letra pequeña, pero más lento.",
        checked = state.photoMode,
        enabled = !state.running,
        onChange = { Engine.setPhotoMode(it) },
    )
    OutlinedTextField(
        value = state.language,
        onValueChange = { Engine.setLanguage(it.trim()) },
        label = { Text("Idioma de la voz") },
        supportingText = {
          Text("Solo en modo ChatGPT: código de idioma para reconocer y hablar, p. ej. es-ES, nl-NL.")
        },
        singleLine = true,
        enabled = !state.running,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.wakeWord,
        onValueChange = { Engine.setWakeWord(it) },
        label = { Text("Palabra de activación (opcional)") },
        supportingText = { Text("Solo en modo ChatGPT: responder solo a frases que lleven esta palabra.") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun LogSection(state: UiState, onCopyLog: () -> Unit) {
  Section("Registro") {
    TextButton(onClick = onCopyLog) { Text("Copiar registro") }
    Text(
        state.log.takeLast(60).joinToString("\n"),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    )
  }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      content()
    }
  }
}

@Composable
private fun StatusLine(ok: Boolean, text: String) {
  Text(
      (if (ok) "✓ " else "○ ") + text,
      color = if (ok) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
  )
}

@Composable
private fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
  Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(title)
      Text(subtitle, style = MaterialTheme.typography.bodySmall)
    }
    Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
  }
}
