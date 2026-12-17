# TowerShare 📋📶

**TowerShare** es una solución de sincronización bidireccional y en tiempo real del portapapeles (texto) entre computadoras con **Windows 10/11** y dispositivos móviles con **Android 12, 13 y 14+** mediante **Bluetooth Classic (RFCOMM / SPP)**.

---

## 🚀 Características Principales

* **Windows ➔ Android (100% Automático):**  
  Al hacer `Ctrl + C` (o clic derecho "Copiar") en cualquier parte de Windows, el texto se envía inmediatamente al celular y se inyecta en el portapapeles de Android **sin requerir ninguna pulsación adicional** (utilizando la **Opción B: Permiso de Superposición / SYSTEM_ALERT_WINDOW**).
* **Android ➔ Windows (Vía Menú Compartir):**  
  Selecciona cualquier texto en cualquier app de Android, pulsa **"Compartir"** y elige **"Enviar a PC (TowerShare)"**. El texto aparecerá al instante en el portapapeles de tu PC listo para hacer `Ctrl + V`.
* **Sin Servidores en la Nube:**  
  La comunicación ocurre directamente entre tu PC y tu teléfono a través de Bluetooth local (canal RFCOMM privado). No depende de Wi-Fi, internet ni cuentas externas.
* **Control de Eco (Loop-Free):**  
  Ambos clientes recuerdan el último texto recibido para evitar bucles infinitos de retroalimentación.
* **Modo Fantasma (100% Invisible y Cero Notificaciones):**  
  La app de Windows puede operar de forma 100% invisible: al minimizar o cerrar con la 'X', **desaparece tanto de la barra de tareas como de la bandeja del sistema (flecha `^` junto al reloj)**. No interrumpe con ningún tipo de globo ni notificación emergente.
* **Atajo Global de Teclado (`Ctrl + Alt + T` o `Ctrl + Alt + Shift + T`):**  
  Estés en cualquier programa o escritorio virtual, presiona esta combinación para **mostrar u ocultar la ventana al instante**, sin necesidad de accesos directos ni iconos visibles.
* **Botón de Cierre Completo:**  
  La ventana incluye un botón directo para cerrar la aplicación por completo y detener el proceso cuando lo desees.
* **Auto-Conexión y Reapertura Inteligente:**  
  TowerShare recuerda permanentemente el último celular conectado y se reconecta automáticamente en segundo plano. Si necesitas volver a abrir la ventana de configuración, basta con presionar el atajo o hacer clic nuevamente en el ejecutable/acceso directo; el proceso invisible detectará la llamada y abrirá la pantalla de inmediato.
* **Instalador Autónomo (Self-Contained):**  
  Incluye `TowerShare_Setup.exe`, un instalador autónomo que instala la aplicación de forma permanente en tu usuario, crea los accesos directos, permite iniciar con Windows y luego puedes borrar el instalador sin problemas.
* **Modo Nube por Internet (`ts` Chrome Extension + Firebase Realtime Database):**  
  Además del modo Bluetooth offline en Windows, incluye la extensión de Chrome **`ts`** (Manifest V3) y soporte integrado en Android para sincronizar por internet en tiempo real (**REST `PUT` + `EventSource` / `OkHttp` SSE**, ~25–75 ms) compatible con redes donde los dominios de Google / Firebase están permitidos, sin dependencias externas ni pausas automáticas del servidor.
* **Modo Portable Dual en `TowerShareWindows.exe` (Sin instalador):**  
  Un único ejecutable autónomo con **dos motores integrados** (**Bluetooth WinRT Offline** con botón `Auto` para detectar el celular en cualquier PC nueva + **Nube Firebase** por SSE/REST puro en .NET 8), configuración portátil en `TowerShare.config.json` junto al `.exe`, interfaz oscura compacta, `Ctrl + Alt + T` (Modo Fantasma) y `Ctrl + Alt + C` (enviar portapapeles ahora).
* **Extensión Bluetooth BLE `"Notas"` (`chrome-notas-bt/`):**  
  Extensión separada en Chrome (Web Bluetooth BLE GATT sin puertos `COM`) con interfaz discreta tipo bloc de notas rápido, `Alt + V`, `Ctrl + Shift + 1`, reconexión con backoff acotado (`6` intentos) y emparejamiento directo con el modo **`BT Notas`** (`BleClipboardServer.kt`) de Android.

---

## ☁️ Modo Nube (`ts` Extensión de Chrome + Firebase)

### 1. Configurar Firebase (una sola vez)
1. Crea un proyecto gratuito en [Firebase Console](https://console.firebase.google.com/) (Plan Spark).
2. Ve a **Build -> Authentication -> Sign-in method**: habilita **Email/Password** (sin registro público).
3. Ve a **Authentication -> Users -> Add user** y crea tu usuario usando el dominio interno `@ts.local` (ej. `usuario@ts.local` y tu contraseña; en el login solo tendrás que escribir `usuario`).
4. Ve a **Build -> Realtime Database -> Create Database**, abre la pestaña **Rules** y pega el contenido de [`firebase/database.rules.json`](firebase/database.rules.json) (aisla los datos en `/clips/$uid` bajo `auth.uid === $uid`).
5. Copia tu **Database URL** (`https://xxxx-default-rtdb.firebaseio.com` o `.firebasedatabase.app`) y tu **Web API Key** (**Project Settings -> General**).

### 2. Instalar la Extensión **`ts`** en Chrome
1. Abre `chrome://extensions/` y activa el **Modo de desarrollador**.
2. Pulsa **"Cargar descomprimida"** y selecciona la carpeta `chrome-ts/`.
3. Abre el ícono de **`ts`**, pulsa **API**, pega tu **Firebase DB URL** y **Firebase API Key**, ingresa tu usuario y contraseña y pulsa **Conectar**.
4. Una vez conectada, la extensión muestra una vista oscura ultra-discreta con **dos botones compactos sin texto** (botón azul para enviar portapapeles y botón rojo para cerrar sesión) y opera sin verificación visual ni notificaciones en pantalla.
5. **Formas de enviar desde Chrome:**
   * Selecciona cualquier texto y presiona **`Alt + V`** (incluso sin hacer `Ctrl + C`).
   * Copia normalmente con **`Ctrl + C`** (soporta texto web, `<input>`, `<textarea>`, `<iframe>` y botones web de *"Copiar"* vía `page-hook.js`).
   * Opcional: en `chrome://extensions/shortcuts` puedes usar `Ctrl + Shift + 1` en modo **Global**.

### 3. Activar en Android (Selector de 3 Modos)
1. Instala el archivo `TowerShare.apk` actualizado.
2. En la parte superior elige el modo separado que necesites:
   * **`BT Windows`:** Bluetooth clásico RFCOMM para usar con `TowerShareWindows.exe` offline.
   * **`BT Notas`:** Servidor BLE GATT (`BleClipboardServer.kt`) para conectar directo con la extensión Chrome `chrome-notas-bt/`.
   * **`Nube ts`:** Firebase Realtime Database (SSE + REST) para usar con `chrome-ts/` o el Modo Nube de `TowerShareWindows.exe`.
3. *(En Modo Nube)* Configura tu **Firebase DB URL / API Key** e inicia sesión con el mismo usuario y contraseña.
4. *(Opcional)* Activa **"Evitar ahorro de batería (Doze)"**, **"Iniciar servicio al encender el teléfono"** o el **Modo directo 0 ms** (con `adb shell appops set com.towershare.app WRITE_CLIPBOARD allow`).
5. **Enviar desde Android a Windows en 1 toque:** Pulsa **`📤 Enviar Portapapeles`** en la notificación persistente, añade el Tile de Ajustes Rápidos **"Enviar a PC (ts)"** o usa el menú **Compartir**.

---

## 📁 Estructura del Proyecto

```text
towerShare/
├── .gitignore
├── .gitattributes
├── README.md
├── TowerShare.apk                          # APK Release compilado (BT Windows + BT Notas BLE + Modo Nube)
├── TowerShareWindows.exe                   # Portable Windows single-file (Bluetooth WinRT + Nube Firebase)
├── TowerShare_Setup.exe                    # Instalador Windows Inno Setup (LZMA2)
├── firebase/
│   └── database.rules.json                 # Reglas estrictas RTDB por usuario (/clips/$uid)
├── chrome-ts/                              # Extensión Chrome MV3 ('ts' - Modo Nube Firebase)
│   ├── manifest.json
│   ├── config.js                           # Configuración base Firebase y dominio @ts.local
│   ├── page-hook.js                        # Hook MAIN world para botones web "Copiar"
│   ├── content.js                          # Captura Alt+V, Ctrl+C, inputs, iframes y Shadow DOM
│   ├── background.js                       # Service Worker: REST PUT + Refresh Token y puente Alt+V
│   ├── offscreen.html / offscreen.js       # EventSource SSE en tiempo real, Keep-Alive port y chequeo zombie
│   └── popup.html / popup.js               # UI oscura discreta (Auth REST + botones azul/rojo)
├── chrome-notas-bt/                        # Extensión Chrome MV3 ('Notas' - Web Bluetooth BLE GATT)
│   ├── manifest.json                       # Permisos MV3 bajo demanda (0% scripts permanentes en webs) y Alt+V / Ctrl+Shift+1
│   ├── background.js                       # Pestaña pineada, captura bajo demanda Alt+V, alarma y cierre idle de offscreen
│   ├── notas.html / bluetooth.js           # Bloc de notas discreto, BLE GATT O(N), sin keepAlive y backoff acotado
│   └── offscreen.html / offscreen.js       # Lectura/escritura silenciosa del portapapeles de Windows
├── windows-client/                         # Cliente Windows en C# (.NET 8 + WinRT)
│   ├── TowerShareWindows.sln
│   └── TowerShareWindows/
│       ├── TowerShareWindows.csproj
│       ├── Program.cs
│       ├── MainForm.cs / MainForm.Designer.cs # UI oscura dual Bluetooth/Nube + Modo Fantasma
│       ├── PortableSettings.cs             # Persistencia JSON portable (TowerShare.config.json)
│       ├── GlobalHotkeyListener.cs         # Atajos globales (Ctrl+Alt+T y Ctrl+Alt+C)
│       ├── BluetoothClient.cs              # Cliente WinRT RFCOMM + Auto-detección de celular
│       ├── FirebaseCloudClient.cs          # Cliente Firebase SSE/REST puro .NET 8
│       ├── ClipboardMonitor.cs             # Monitor asíncrono no bloqueante con anti-eco 1.5s
│       └── Protocol.cs
└── android-server/                         # Servidor Android en Kotlin (API 26 a 34+)
    └── app/src/main/java/com/towershare/app/
        ├── MainActivity.kt                 # Selector 3 modos (BT Windows / BT Notas / Nube ts)
        ├── BluetoothServerService.kt       # Foreground Service Bluetooth (RFCOMM clásico + BLE GATT)
        ├── BleClipboardServer.kt           # Peripheral BLE GATT + Advertiser adaptativo para Notas
        ├── CloudSyncService.kt             # Foreground Service Nube (Watchdog, WifiLock, handoff)
        ├── FirebaseSyncManager.kt          # Auth REST + OkHttp SSE + RTDB PUT
        ├── CloudSessionStore.kt            # EncryptedSharedPreferences + ajustes Firebase
        ├── ClipboardInjector.kt            # Overlay 1x1 (450ms) + modo 0ms ADB
        ├── ClipboardSender.kt              # Despacho unificado Bluetooth / Nube
        ├── ShareActivity.kt                # Receptor ACTION_SEND ("Compartir")
        ├── TransparentCopyActivity.kt      # Respaldo aislado para copiar al portapapeles
        ├── TransparentSendActivity.kt      # Lectura/envío en 1 toque
        ├── QuickSendTileService.kt         # Tile de Ajustes Rápidos ("Enviar a PC (ts)")
        ├── ClipboardActionReceiver.kt      # Botón rápido en notificación
        ├── BootReceiver.kt                 # Auto-inicio opcional tras reinicio
        └── Protocol.kt
```

---

## ⚙️ Requisitos Previos

### En la PC (Windows):
* Windows 10 (versión 19041 o superior) o Windows 11.
* Adaptador Bluetooth encendido.
* Visual Studio 2022 (con carga de trabajo *.NET Desktop Development*) o [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0).

### En el Celular (Android):
* Android 12, 13 o 14+ (compatible desde Android 8.0 Oreo).
* Bluetooth encendido.
* Android Studio (Hedgehog / Iguana o superior) con SDK 34.

---

## 🛠️ Instrucciones de Compilación y Configuración

### 1. Preparar la App de Android

1. Abre la carpeta `android-server` en **Android Studio**.
2. Deja que Gradle sincronice las dependencias del proyecto.
3. Conecta tu celular mediante USB (con depuración USB activa) o genera el APK:  
   * En Android Studio: Menú `Build` > `Build Bundle(s) / APK(s)` > `Build APK(s)`.
4. Instala y abre la app **TowerShare** en tu celular:
   * Acepta los permisos de **Bluetooth** y **Notificaciones**.
   * Pulsa el botón **"Autorizar 'Aparecer encima'"** y activa el interruptor para TowerShare (esto habilita la copia 100% automática cuando Windows envía texto).
   * Pulsa el botón **"Iniciar Servidor"**. Verás una notificación persistente indicando que está esperando conexión.

---

### 2. Preparar la App de Windows

1. Abre la solución `windows-client/TowerShareWindows.sln` en **Visual Studio 2022**.
2. Compila el proyecto en modo `Release` o `Debug`.  
   *(También puedes compilarlo por terminal ejecutando `dotnet build windows-client/TowerShareWindows/TowerShareWindows.csproj -c Release`)*.
3. Ejecuta la aplicación `TowerShareWindows.exe`.

---

## 📲 Modo de Uso Diario

1. **Emparejamiento (Solo la primera vez):**
   * Ve a `Configuración de Windows` > `Bluetooth y dispositivos` > `Agregar dispositivo`.
   * Empareja tu celular Android con la computadora.
2. **Iniciar la conexión:**
   * En el celular: Abre TowerShare y verifica que diga *"Servidor activo: esperando conexión"*.
   * En la PC: Abre TowerShare, selecciona tu celular en la lista desplegable y pulsa **"Conectar"**.
   * El estado cambiará a **"Conectado"** (verde) en ambos dispositivos.
3. **¡A compartir!**
   * **De PC a Celular:** Copia cualquier texto en tu PC (`Ctrl + C`). Inmediatamente estará en el portapapeles de tu celular listo para pegar (`Pegar`).
   * **De Celular a PC:** Selecciona cualquier texto en cualquier aplicación del celular, pulsa **Compartir**, elige **"Enviar a PC (TowerShare)"**, y de inmediato lo tendrás en el portapapeles de Windows listo para `Ctrl + V`.

---

## 📦 Subir a GitHub

Para inicializar o subir este proyecto a tu repositorio de GitHub, ejecuta desde la raíz de este directorio:

```bash
git add .
git commit -m "Initial commit: TowerShare Windows client and Android server"
git branch -M main
git remote add origin https://github.com/TU_USUARIO/TU_REPOSITORIO.git
git push -u origin main
```

---

## 🔒 Privacidad y Seguridad
* La transferencia se realiza exclusivamente punto a punto vía Bluetooth RFCOMM con el cifrado de enlace propio de la norma Bluetooth.
* No se guardan historiales de texto en bases de datos ni se recopila telemetría.
