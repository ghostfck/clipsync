<p align="center">
  <img src="assets/clipsync_logo.svg" alt="ClipSync" width="96" height="96" />
</p>

# ClipSync

**Copia en un dispositivo, pega en el otro. Sin nube, sin cuentas, sin vueltas.**

ClipSync sincroniza tu portapapeles —texto e imágenes— entre tu PC con Windows y tu teléfono Android, usando solo tu red Wi-Fi de casa. Copias algo en el teléfono y aparece en tu PC. Copias algo en la PC y aparece en tu teléfono. Así de simple.

## ¿Por qué existe?

Nació de una necesidad bien concreta: pasar notas, enlaces, contraseñas temporales y textos rápidamente entre dispositivos sin tener que mandárselos a uno mismo por WhatsApp, correo o notas en la nube.

La idea era que transferir algo fuera tan rápido como copiar y pegar, sin abrir otra app, sin subir nada a internet y sin dejar tus textos dando vueltas por servidores ajenos. Por eso ClipSync solo funciona en tu red local: tus cosas nunca salen de tu casa.

## Qué hace

- **Texto en ambos sentidos, al instante.** Copias en un lado y llega al otro en segundos.
- **Imágenes también.** Capturas, fotos e imágenes copiadas viajan entre la PC y el teléfono, listas para pegar.
- **Historial.** Todo lo que sincronizas queda en un registro con hora, para volver a copiarlo cuando lo necesites. Puedes limpiarlo cuando quieras y elegir cada cuánto se limpia solo.
- **Fijados.** Guarda lo que usas seguido —una dirección, un enlace, un texto que repites— y se sincroniza entre ambos dispositivos.
- **Cola pendiente.** Si tu PC está apagada cuando intentas enviar algo desde el teléfono, queda guardado y se envía cuando vuelva a conectarse.
- **Capturas automáticas (opcional).** Si lo activas, cada captura de pantalla que tomes en el teléfono se envía sola a tu PC.
- **Modo en segundo plano (opcional, con Shizuku).** Para que todo lo que copies se envíe solo, sin tocar la notificación. Es opcional y viene apagado.
- **Solo en tu Wi-Fi.** ClipSync reconoce tu red de casa y se queda en reposo en cualquier otra red o con datos móviles. Nada se envía fuera de tu Wi-Fi permitido.
- **Actualizaciones dentro de la app.** Cuando hay una versión nueva, te avisa y la puedes descargar e instalar desde Ajustes, con verificación de integridad.

## Cómo funciona la conexión

1. Tu PC con Windows abre un pequeño servidor en tu red local y tu teléfono lo encuentra solo, sin que tengas que escribir direcciones IP.
2. Ambos se conectan por tu Wi-Fi y se reconocen con un PIN. En la primera instalación, Windows genera un PIN de 6 dígitos automáticamente; ese mismo PIN va en el teléfono.
3. Con el PIN activo, todo lo que viaja entre tus dispositivos va cifrado de extremo a extremo (AES-256-GCM). Sin PIN, la app te avisa que el tráfico iría en claro, así que mejor no lo vacíes.
4. Nada pasa por internet: no hay nube, no hay cuentas y no hay servidores externos. Si tu Wi-Fi se cae, ClipSync simplemente espera.

## Instalación

### 1. Instala la app en tu PC

Descarga `ClipSyncSetup.exe` desde [Releases](https://github.com/ghostfck/clipsync/releases), instálalo y ábrelo. Quedará en la bandeja del sistema, junto al reloj. Al abrirlo por primera vez, se genera tu PIN: lo verás en Ajustes.

> **Nota sobre Windows SmartScreen:** Al ser un proyecto independiente sin certificado de firma comercial, Windows puede mostrar el aviso *"Windows protegió su PC"*. Es normal: puedes pulsar **Más información → Ejecutar de todas formas**, verificar el archivo con el hash SHA-256 en las notas del Release o compilarlo tú mismo desde el código.

### 2. Instala la app en tu teléfono

Descarga `ClipSync.apk` desde [Releases](https://github.com/ghostfck/clipsync/releases) e instálalo (Android te pedirá permiso para instalar desde esta fuente, es normal). Abre ClipSync, escribe el mismo PIN de tu PC y toca **Iniciar**.

### 3. Conéctalos

Asegúrate de que ambos estén en el mismo Wi-Fi. El teléfono encuentra tu PC solo y, al conectarse, la notificación te muestra **Conectado**. Si no aparece, toca **Buscar en este Wi-Fi** en el teléfono.

### 4. Copia y pega

- **Del teléfono a la PC:** copia un texto o una imagen como siempre. Si activas el modo en segundo plano, llega solo; si no, baja la barra de notificaciones y toca **A PC**.
- **De la PC al teléfono:** copia un texto o una imagen en Windows y aparecerá en tu teléfono, listo para pegar desde el teclado (Gboard o Samsung Keyboard).
- **Textos largos:** si copias un texto muy grande en Windows, ClipSync lo divide solo en partes seguras y la primera parte queda lista en el portapapeles; el resto queda ordenado en el Registro.

## Guía rápida de uso

- **Registro:** todo lo sincronizado, con hora. Toca un texto largo para expandirlo, usa el icono del portapapeles para copiarlo de nuevo y **Limpiar registro** para borrarlo todo.
- **Fijados:** toca el icono de fijar en cualquier entrada del Registro o de la Cola para guardarla. Los fijados no se borran con la limpieza automática.
- **En cola:** lo que intentaste enviar con la PC apagada. Desde ahí puedes enviarlo ahora, enviar todo o vaciar la cola. En Ajustes puedes poner el envío automático al conectar.
- **Capturas y galería:** en Ajustes puedes activar que las capturas se envíen solas y que las imágenes recibidas se guarden también en tu galería.
- **Wi-Fi permitido:** en Ajustes → Redes Wi-Fi permitidas agrega tu Wi-Fi de casa. Fuera de ahí, ClipSync descansa y no envía nada.
- **Ajustes:** todo lo anterior, el PIN, la retención del historial y las actualizaciones viven en la pantalla de Ajustes, en ambas apps.

## Privacidad y seguridad, en claro

- **Tu portapapeles es información sensible.** Por eso el tráfico va cifrado con el PIN activo y nada sale de tu red local.
- **El historial queda guardado en tu propio equipo**, en cada dispositivo, con la retención que elijas (diaria por defecto). No está cifrado en disco: si alguien tiene acceso a tu PC o a tu teléfono desbloqueado, podría leerlo. Límpialo cuando lo necesites.
- **El PIN sí se guarda cifrado** en ambos dispositivos (DPAPI en Windows, Keystore en Android).
- **Shizuku es opcional** y usa permisos elevados de Android. Si no lo necesitas, déjalo apagado: la app funciona igual con el botón **A PC**.

## Compilar desde el código

Solo si quieres compilarlo tú mismo. Para usar la app, basta con los instaladores de Releases.

**Windows** (PowerShell, desde la raíz del repo):

```powershell
cd clipsync-windows
python -m venv .venv
.\.venv\Scripts\pip install -r requirements.txt
.\.venv\Scripts\pytest -v
.\.venv\Scripts\python run.py --show
```

Para generar el instalador:

```powershell
powershell -ExecutionPolicy Bypass -File clipsync-windows\installer\build_windows.ps1
```

**Android:** abre la carpeta `clipsync-android` en Android Studio (JDK 21 / Android SDK 34), o genera el APK con:

```powershell
powershell -ExecutionPolicy Bypass -File clipsync-android\build_apk.ps1
```

## Estructura del proyecto

```text
clipsync/
├── assets/              # Logotipo e iconos
├── clipsync-windows/    # App de escritorio + servidor local + instalador
├── clipsync-android/    # App de Android en Kotlin (Jetpack Compose)
└── README.md
```

## Licencia

Distribuido bajo licencia **MIT**. Consulta [LICENSE](LICENSE) para más detalles.

## Una nota honesta sobre cómo se hizo

Esta aplicación fue construida con asistencia de inteligencia artificial (vibe coding) y probada a mano por su autor en su propio equipo, en Windows y en Android. Si encuentras algo que no funciona como esperas, abre un issue: toda ayuda para mejorarla es bienvenida.
