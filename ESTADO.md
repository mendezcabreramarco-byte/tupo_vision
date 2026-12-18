# Estado del proyecto — 28 nov 2026

Para cualquier sesión de Claude Code que arranque en este repositorio: léelo antes de tocar nada.

## Qué es

Faro (antes Tupo Vision): app Android (Kotlin, identificador `com.marcomendez.faro`; el código sigue en el paquete `com.keonyrus.tupovision`) para una persona con ~80% de pérdida de visión que lleva gafas Meta con cámara. La app conecta el micrófono y el vídeo de las gafas con Gemini Live (`gemini-3.8-live`, WebSocket bidireccional): el usuario habla, el modelo ve lo que él tiene delante y responde en voz. Hay un modo texto alternativo contra ChatGPT (`Engine.kt`, `FALLBACK_MODELS`). El usuario habla español; móvil Samsung S24.

## Cómo se compila y se instala (sin cable)

No hay USB ni entorno Android local: **todo sale de GitHub Actions**.

- Cada push a `main` lanza `.github/workflows/build.yml`: compila `assembleDebug`, publica el APK en la release `latest` y vuelca el resultado (log, errores, APK) en la rama `ci`.
- Para ver si un build pasó: `git fetch origin ci && git show origin/ci:STATUS` (y `errors.log` / `build-tail.log` en esa rama).
- El usuario instala el APK desde la release `latest` en el móvil.
- No hay registro (logcat) del móvil: los fallos en el dispositivo solo se conocen por lo que el usuario cuenta o por lo que la app muestra/dice. Por eso todos los errores deben decirse en voz.

## Estado real

La app se escribió a ciegas (sin poder ejecutarla) durante dos días. Cada función compila pero casi nada está probado en el dispositivo. Regla acordada: **no añadir funciones nuevas hasta que lo básico sea sólido**, en este orden:

1. Conversar y el modo en espera funcionan siempre.
2. Todos los errores se dicen en voz (cuota, sin conexión, sin GPS…).
3. Cámara solo bajo demanda (la luz de las gafas no se puede ni se debe tapar; cámara apagada = sin luz y menos cuota/batería).
4. Ubicación y rutas, probadas en la calle.

## Fallos observados e hipótesis (sin confirmar, no hay logs)

- **"Suena pero no me responde"**: (a) cuota gratuita de Gemini agotada — el error salía solo en pantalla; (b) Samsung duerme la app en segundo plano y la reinicia sin micrófono — mitigación: Ajustes → Aplicaciones → Faro → Batería → "Sin restricciones"; (c) la puerta de ruido añadida el 27 nov tapaba la voz floja por Bluetooth.
- **"¿Dónde estoy?" no busca**: si Gemini rechaza el setup completo, la app reintenta con `fullSetup=false` (sin herramientas: ni ubicación ni rutas ni notas) y antes no lo decía; además Android no da ubicación en segundo plano tal como está declarada la app.

## Cambios del 28 nov (esta sesión)

- Quitada la puerta de ruido local en `GeminiLive.micLoop` — la detección de actividad de voz queda del lado de Gemini (`automaticActivityDetection`).
- `Engine.fail()` acepta ahora un texto `spoken` y lo dice por TTS local (`speakAloud`, voz es-ES), de modo que cuota agotada, clave rechazada, conexión rechazada y conexión perdida se anuncian en voz aunque Gemini esté caído. `Engine.announce()` es la versión pública (log + voz).
- Al conectar en modo básico (sin herramientas) la app lo avisa en voz.
- **Reinicio automático de la conversación**: el síntoma real no era Samsung matando la app sino la sesión de Gemini cortándose y obligando a parar/arrancar a mano. Ahora, tras 6 reconexiones fallidas, la app reinicia la conversación entera una vez (avisando en voz) antes de rendirse; y un toque en la patilla con la sesión muerta (`GeminiLive.isAlive == false`) repara en vez de parar.
- **Auto-update sin tiendas** (`Updater.kt`): al arrancar, cada 6 h y al abrir la app (como mucho una vez por hora), la app consulta la release `latest` del repo, compara el número de build con su `versionCode`, descarga el APK y se instala encima (PackageInstaller con el permiso UPDATE_PACKAGES_WITHOUT_USER_ACTION, aviso en voz, espera a que no haya conversación; la primera actualización tras instalar a mano siempre pide confirmar, y si la app está en segundo plano la confirmación queda en una notificación). Requiere: (1) permiso "instalar aplicaciones desconocidas" para Faro, una vez; (2) **firma fija**.

## Nombre e identidad

Fork de [Tupo Vision](https://github.com/KeonyRus/tupo_vision) de KeonyRus (licencia MIT; conservar su LICENSE y el crédito). Desde el 15 dic 2026 se llama **Faro** con identificador propio `com.marcomendez.faro`, para no registrar en Meta la identidad del autor original. Cambiar el identificador la convierte en otra app: hubo que reinstalar y la versión vieja (`com.keonyrus.tupovision`) no se actualiza a esta.

## Firma

El workflow firma con la clave del secreto `SIGNING_KEYSTORE_B64` (+ `SIGNING_KEYSTORE_PASSWORD`); sin secretos usa una clave desechable distinta por build, que obliga a desinstalar para actualizar y rompe el auto-update. El keystore vivía fuera del repo, en `~/Desktop/tupo-vision-firma/`; esa carpeta desapareció el 15 dic 2026 y la única copia conocida es el secreto de GitHub, que no se puede volver a descargar. Nunca subir el `.p12` ni la clave al repositorio. Al pasar de clave desechable a fija hay que desinstalar la app una última vez (se pierden los ajustes guardados, Gemini incluida).

## Pendiente

- Añadir los secretos de firma al repo (Settings → Secrets and variables → Actions).
- Cámara bajo demanda ("mira esto", modo guía, leer algo); mientras solo se habla, cámara apagada.
- Ubicación en segundo plano (revisar permisos declarados / foreground service type).
- Probar en la calle ubicación y rutas.
- Confirmar las hipótesis de arriba cuando haya forma de ver registro.
