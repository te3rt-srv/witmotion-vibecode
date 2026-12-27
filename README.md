# WTVB05 Vibración — app Android (Kotlin)

Aplicación Android nativa (Kotlin) que replica en el teléfono la funcionalidad del programa de PC
(`main.py`) para el sensor de vibración **Witmotion WTVB05-485** conectado por **Modbus RTU** a
través de un adaptador **USB–RS485** enchufado al teléfono con un cable/adaptador **OTG USB-C**.

> APK listo para instalar: **`dist/WTVB05-Vibracion.apk`** (versión 1.1, compilación *debug*, firmada
> con la clave de depuración de Android; no es una versión de publicación en Google Play).

### Novedades de la versión 1.1

- **Corrección crítica del puerto USB serie**: ya no se llama al driver con `timeout = 0` (en
  `usb-serial-for-android` eso bloqueaba `requestWait()` indefinidamente, sobre todo en FTDI). El
  vaciado de entrada usa `purgeHwBuffers` cuando el driver lo soporta (CP21xx, FTDI, PL2303) y, si
  no (CH34x, CDC-ACM), lecturas con timeout positivo corto. Las lecturas usan buffers de ≥ 64 bytes
  y guardan el excedente para no perder bytes.
- **Robustez**: vaciado de entrada sólo tras errores o respuestas incompletas/incorrectas; permiso
  USB con estado propio y cancelación si se retira el cable; recepción de eventos USB de conexión y
  desconexión (la lista se actualiza sola y una medición en curso termina con aviso claro); lectura
  de temperatura en el hilo de trabajo; configuración persistida en `SharedPreferences`; cierre de
  sesión sin carreras; exportación CSV truncando el archivo (`"wt"`); `fixed6` compatible con
  `printf` para valores negativos que redondean a cero.
- **Rendimiento y memoria**: espectro cancelable que procesa los ejes secuencialmente reutilizando
  buffers, con aviso si falta memoria (`OutOfMemoryError`); límite de caché del kernel de Bluestein
  (libera ~33 MB para N muy grandes); espera activa de 0,5 ms en la consulta continua; diezmado por
  píxel del gráfico con escala precalculada; gráfico dividido en `PlotView.kt`, `CursorManager.kt` y
  `SharedX.kt`; matemática de cursores extraída a `core/CursorMath.kt` y cubierta por pruebas.
- **Experiencia de uso**: servicio en primer plano con *wake lock* parcial durante la medición (la
  adquisición sigue aunque la pantalla se apague o la app pase a segundo plano, con notificación
  discreta), pantalla siempre encendida mientras la app está visible y mide, textos y colores en
  recursos (`strings.xml`/`colors.xml`), descripciones de accesibilidad en los gráficos,
  `CursorBarController.detach()` al destruir vistas y manejo de errores del espectro en la interfaz.
- **Publicación**: versión 1.1 (versionCode 2), compilación *release* con R8 y reducción de recursos
  (APK ~1,9 MB), reglas *keep* para los drivers de `usb-serial-for-android`, firma opcional desde
  `android/keystore.properties`.

---

## 1. Qué incluye

| Pestaña | Contenido |
|---|---|
| **Conexión** | Lista de adaptadores USB–RS485 detectados (CH340/CH341, CP2102, FTDI, PL2303, CDC-ACM…), botón ↻ para actualizar, selección de baudios (4800–230400, por defecto 9600), dirección Modbus en hexadecimal (por defecto `0x50`, rango `0x01`–`0x7F`), Conectar / Desconectar, estado y temperatura del sensor, y opción **«Simulador (sin sensor)»** para probar la app sin hardware. |
| **Medición** | Modo **Consulta continua (Modbus)** (1–200 Hz; duración 0.1–3600 s; opción de forma de onda en tiempo real) o **Ráfaga FIFO 1024 muestras** (64 Hz–32 kHz; escribe el registro SR `0x29` con desbloqueo y guardado). Botones ▶ Iniciar / ■ Detener, barra de progreso, resumen de la medición (muestras, duración, frecuencia efectiva, avisos y errores) y exportación a CSV de forma de onda y espectro. |
| **Onda** | Tres gráficos enlazados (Aceleración X/Y/Z en g frente a tiempo en s) con zoom y desplazamiento. Barra de herramientas: **Mover / Zoom X / Zoom Y / Zoom XY**, Zoom por defecto, **Cursores** (armónicos o bandas laterales, con nº de líneas, fundamental/central, espaciado y botón Ubicar), **Quitar DC (centrar en 0)** y exportación a CSV. |
| **Espectro** | FFT de un lado de X/Y/Z (algoritmo propio, radix-2 + Bluestein para cualquier N). Ventana **Hann / Hamming / Blackman / Rectangular**, escala **Amplitud (g)** o **dB (ref. 1 g)**, **Quitar DC en el FFT**, cursores de armónicos/bandas laterales, texto de picos dominantes (`Pico dominante → X: … | Y: … | Z: …`, `fs`, `N`, `Δf`) y exportación a CSV. |

### Gestos en los gráficos (Onda y Espectro)

- **Arrastrar** (con el modo *Mover*): desplaza la vista.
- **Zoom X / Zoom Y / Zoom XY**: arrastra un rectángulo para ampliar esa zona.
- **Pellizcar** con dos dedos: zoom alrededor del punto medio (en la forma de onda, el eje X está
  enlazado entre X, Y y Z y el eje Y se ajusta por gráfico).
- **Doble toque**: restablece el zoom. En la forma de onda, el botón *Zoom por defecto* hace lo mismo.
- **Cursores** (casilla *Cursores*): toca el gráfico para colocar las líneas; arrastra una línea para
  moverla (en Armónicos, la línea Hm fija la fundamental `f1 = x/m`; en Bandas laterales, la línea
  central mueve el centro y las demás fijan el espaciado). Los campos de la barra permiten escribir
  directamente el nº de armónicos/bandas, la posición y el espaciado.

---

## 2. Instalación en el teléfono

1. Copia `dist/WTVB05-Vibracion.apk` al teléfono (cable USB, correo, Drive…).
2. Ábrelo en el teléfono y acepta instalar desde «orígenes desconocidos» / permitir la instalación
   de apps desconocidas para la app de archivos que uses.
3. También por cable con ADB: `adb install -r dist/WTVB05-Vibracion.apk`.
4. Requisitos: **Android 7.0 (API 24) o superior**, soporte **USB host (OTG)**. No requiere permisos
   de ubicación ni de almacenamiento: los CSV se guardan con el selector de archivos del sistema
   (normalmente en *Descargas*). Durante una medición la app usa un servicio en primer plano (con
   notificación «Adquiriendo datos del sensor…») y un *wake lock* parcial para no interrumpir
   capturas largas; la pantalla permanece encendida mientras la app está visible y mide.
5. Si se retira el adaptador USB durante una medición, la app se desconecta limpiamente y avisa
   («El sensor USB se retiró durante la medición»); la lista de dispositivos se actualiza al
   conectar o retirar adaptadores.

### Conexión física

- Adaptador **USB–RS485** (CH340, CP2102, FTDI, PL2303 o CDC-ACM estándar) → teléfono por OTG.
- Sensor WTVB05-485 al otro extremo. Cableado RS485: **rojo = VCC (5–36 V), amarillo = A,
  verde = B, negro = GND**.
- Valores de fábrica: **9600 baudios**, dirección Modbus **0x50**.
- La primera vez Android pedirá permiso para acceder al dispositivo USB; concédelo.

---

## 3. Uso paso a paso

1. **Conexión**: elige el adaptador (o «Simulador (sin sensor)»), baudios y dirección, pulsa
   **Conectar**. Si todo va bien se muestra `Conectado – Temperatura: xx.x °C` y el botón pasa a
   **Desconectar**.
2. **Medición**:
   - *Consulta continua*: frecuencia de consulta (1–200 Hz), duración y opción de ver la onda en
     tiempo real. La frecuencia real está limitada por los baudios (≈ baudios/190 Hz): con 9600
     baud ≈ 50 Hz; con 115200 baud se alcanzan los 200 Hz. Si pides más de lo que permite el
     puerto, la app avisa y el resumen indica la frecuencia efectiva conseguida.
   - *Ráfaga FIFO*: frecuencia interna del sensor (64 Hz–32 kHz); la duración es `1024/fs`. La app
     cambia el registro SR (`0x29`) si hace falta (desbloqueo con clave `0xB588` → escritura →
     guardado en memoria del sensor, registro `0x00`) y lee el FIFO de aceleración cruda (`0x2C`,
     1024 muestras X/Y/Z). Es la única forma de analizar vibración de alta frecuencia.
   - Pulsa **▶ Iniciar**; **■ Detener** cancela una medición en curso.
   - Al terminar, **Forma de onda → CSV** y **Espectro → CSV** quedan activos.
3. **Onda**: explora la forma de onda, activa *Quitar DC* si quieres centrar cada eje en 0 (afecta
   también al CSV de forma de onda), coloca cursores y activa *Forma de onda → CSV*.
4. **Espectro**: elige ventana, escala y DC; el espectro se recalcula solo. Activa *Espectro → CSV*.

### Formato de los CSV

- Forma de onda: cabecera `tiempo_s,ax_g,ay_g,az_g`, una fila por muestra con 6 decimales
  (`%.6f`), coma como separador. Si *Quitar DC* está marcado, se resta a cada eje su valor medio
  (incluida la gravedad), igual que en pantalla.
- Espectro: cabecera `frecuencia_hz,ax_g,ay_g,az_g`, 6 decimales. **Siempre en amplitud (g)**, aunque
  el gráfico esté en dB (igual que en el programa de PC).
- Nombres sugeridos: `wtvb05_onda_AAAAMMDD_HHMMSS.csv` y `wtvb05_espectro_AAAAMMDD_HHMMSS.csv`.
- La exportación abre el documento en modo truncado (`"wt"`) para no dejar datos antiguos si se
  sobrescribe un archivo existente.
- Compatibles con `numpy.savetxt(..., delimiter=",", header=..., comments="", fmt="%.6f")` y con
  `tools/procesamientos_fo.py`.

### Simulador

«Simulador (sin sensor)» genera tres ejes con componentes senoidales en 7, 18, 33, 150 y 600 Hz
(amplitudes 0.30, 0.10, 0.05, 0.04 y 0.02 g, escaladas por eje), offsets, desfases y ruido, con
redondeo a la resolución del sensor (16 g / 32768). Sirve para probar todo el flujo (ambos modos,
gráficos, cursores y exportación) sin hardware.

---

## 4. Compilar desde el código fuente

Requisitos: **JDK 17**, **Android SDK** con `platforms;android-35` y `build-tools;35.0.0`
(Android Studio lo instala automáticamente) y conexión a internet la primera vez (Gradle descarga
dependencias, incluido `usb-serial-for-android` desde JitPack).

```powershell
# Windows (PowerShell)
$env:JAVA_HOME = "C:\ruta\al\jdk-17"
$env:ANDROID_HOME = "C:\ruta\al\sdk"      # o crea android\local.properties con sdk.dir=...
cd android
.\gradlew.bat assembleDebug              # genera app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat testDebugUnitTest          # 57 pruebas unitarias JVM
.\gradlew.bat lintDebug                  # análisis estático (0 errores)
.\gradlew.bat assembleRelease            # R8 + reducción de recursos
```

```bash
# Linux / macOS
cd android
./gradlew assembleDebug testDebugUnitTest lintDebug
```

**Compilación *release* y firma**: `assembleRelease` aplica R8 (`isMinifyEnabled`) y reducción de
recursos (`isShrinkResources`) y conserva por reflexión los drivers de `usb-serial-for-android`
(`proguard-rules.pro`). Sin firma configurada genera `app\build\outputs\apk\release\app-release-unsigned.apk`.
Para firmar, crea `android/keystore.properties` (no lo subas al repositorio):

```properties
storeFile=wtvb05-release.jks        # ruta relativa a android/
storePassword=...
keyAlias=...
keyPassword=...
```

y ejecuta `.\gradlew.bat assembleRelease`; el APK firmado queda en
`app\build\outputs\apk\release\app-release.apk`.

También se puede abrir la carpeta `android/` directamente en Android Studio (Ladybug o posterior).

Versiones: Gradle 8.10.2 (wrapper incluido), Android Gradle Plugin 8.7.3, Kotlin 2.2.10,
`compileSdk 35`, `targetSdk 34`, `minSdk 24`, `usb-serial-for-android 3.12.0`, Material 1.12.0.
Paquete: `com.witmotion.wtvb05`.

Los iconos PNG para Android 7.0–7.1 (API < 26) se regeneran con
`venv\Scripts\python.exe android\tools\gen_icons.py` (requiere Pillow); en API 26+ se usa el icono
adaptativo vectorial.

---

## 5. Estructura del proyecto

```
main.py, tools/procesamientos_fo.py, requirements.txt   Programa de PC original (sin cambios)
dist/WTVB05-Vibracion.apk                               APK compilado (debug)
android/
  gradlew, gradlew.bat, gradle/wrapper/                 Gradle wrapper 8.10.2
  build.gradle.kts, settings.gradle.kts, gradle.properties
  tools/gen_icons.py                                    Generador de iconos PNG
  app/build.gradle.kts, proguard-rules.pro
  app/src/main/AndroidManifest.xml
  app/src/main/java/com/witmotion/wtvb05/
    core/        Protocol, Sensor (ModbusSensor, SensorError, AbortedException), SimulatedSensor,
                 Buffer (GrowBuffer), Acquisition (poll/FIFO), Fft (radix-2 + Bluestein),
                 Analysis (ventanas, espectro cancelable, interpolación/remuestreo, picos),
                 Fmt (fmtG, fixed6, CSV), Types (MeasMode, WindowType), CursorMath (cursores)
    usb/         UsbSerialIo (usb-serial-for-android) y UsbDevices (detección y nombre del chip)
    service/     MeasurementService (servicio en primer plano + wake lock parcial)
    session/     WtvbSession (estado compartido, configuración persistente, conexión USB/simulador,
                 eventos USB, medición, espectro, CSV)
    ui/          MainActivity (TabLayout + ViewPager2, pantalla encendida al medir),
                 ConnectionFragment, MeasurementFragment, WaveformFragment, SpectrumFragment,
                 PlotView.kt (PlotView, Curve, DragMode), CursorManager.kt, SharedX.kt,
                 CursorBarController, CsvExportLauncher, SessionViewModel, Ui.kt
  app/src/main/res/    layouts, temas Material 3, colores, cadenas, iconos (incl. icono de notificación)
  app/src/test/java/com/witmotion/wtvb05/core/
                 ProtocolAndFmtTest, FftAndAnalysisTest, ModbusSensorTest (+ FakePort y tramas
                 de prueba), AcquisitionTest, CursorMathTest
```

### Arquitectura

- **`core/`** es Kotlin puro (sin Android) y es la traducción directa de la lógica de `main.py`:
  tramas Modbus RTU con CRC16, lecturas/escrituras de registros, lectura del FIFO con sincronización
  por cabecera, tramas «no listo» y comprobación de CRC, sensor simulado, adquisición en consulta
  continua (marcas de tiempo y avisos de lecturas fallidas) y FIFO (3 reintentos), FFT propia
  (potencias de 2 y Bluestein para N arbitrario) y cálculo del espectro con ventanas periódicas,
  remuestreo a malla uniforme, amplitud de un lado (senoidal de amplitud A → A) y picos dominantes.
- **`session/WtvbSession`** concentra el estado (conexión, configuración persistente, buffer,
  espectro) y notifica a las pestañas mediante `SessionListener`. La adquisición, la temperatura,
  el espectro (un solo hilo, cancelable, con protección frente a `OutOfMemoryError`) y la
  exportación se ejecutan en hilos secundarios daemon; los resultados se publican en el hilo
  principal. Gestiona el permiso USB, los eventos de conexión/desconexión de adaptadores, el
  servicio en primer plano y un cierre ordenado (`shutdown` idempotente). El estado se conserva al
  girar la pantalla (`configChanges`) y al cambiar de pestaña (las 4 pestañas se mantienen vivas
  con `offscreenPageLimit = 3`).
- **`service/MeasurementService`** mantiene el proceso en primer plano con notificación y un
  *wake lock* parcial (límite de seguridad de 4 h) mientras hay una medición activa.
- **`ui/PlotView.kt`** dibuja los gráficos directamente con `Canvas` (sin librerías de terceros):
  rejilla, ejes con marcas «bonitas», diezmado por píxel cuando hay muchos puntos, zoom/pan/pinza,
  selección de rectángulo, doble toque y cursores. `CursorManager` delega la matemática en
  `core/CursorMath` y `SharedX` comparte el eje X entre los tres gráficos de la onda.
- **`ui/*Fragment`** replican los controles y textos del programa de PC; todos los textos de la
  interfaz están en `res/values/strings.xml` y los colores en `colors.xml`.

---

## 6. Verificación realizada y limitaciones

- Compilación limpia con Gradle wrapper (`assembleDebug`) y **57 pruebas unitarias JVM** en verde:
  CRC/framas Modbus, escalado, formato y CSV (incluido `fixed6` con `-0.0` y negativos que
  redondean a cero), FFT (potencias de 2 y longitudes arbitrarias frente a DFT directa), ventanas y
  amplitudes del espectro, interpolación, remuestreo uniforme, cancelación del espectro, picos
  dominantes, `ModbusSensor` con puerto serie simulado (lecturas, excepciones, CRC, FIFO completo,
  «no listo», ruido previo a la cabecera, CRC corrupto, cancelación, desbloqueo/escritura/guardado
  de SR y vaciado de entrada sólo tras fallos), `Acquisition` (consulta continua con y sin tiempo
  real, parada, lecturas fallidas, FIFO con reintentos) y `CursorMath` (modos, multiplicadores,
  etiquetas, búsquedas binarias y dato más cercano).
- `lintDebug` sin errores (24 avisos informativos de accesibilidad, dependencias y overdraw);
  `assembleRelease` verificado con R8 y reducción de recursos (drivers USB conservados en
  `mapping.txt`); APK *debug* verificado con `apksigner verify` y `zipalign -c -P 16 4`.
- **No se ha podido probar en un teléfono físico ni con un sensor real** en el entorno de
  desarrollo (no había dispositivo ni emulador disponibles). El camino USB serie
  (`UsbSerialIo` + permiso USB + `connectUsbNow`), el servicio en primer plano, el *wake lock* y la
  interfaz se han revisado estáticamente, pero conviene una primera prueba con el sensor y el
  adaptador reales. Con el simulador se puede validar el resto del flujo sin hardware.
- El adaptador USB–RS485 debe ser compatible con `usb-serial-for-android` (la mayoría de CH340,
  CP210x, FTDI, PL2303 y CDC-ACM lo son). Algunos chips clonados o modos propietarios pueden no
  detectarse.
- En modo consulta continua la frecuencia máxima depende de los baudios (≈ baudios/190 Hz) y del
  adaptador; para alta frecuencia usa la ráfaga FIFO.
- La ráfaga FIFO modifica el registro SR del sensor y lo guarda en su memoria (igual que el
  programa de PC); el tiempo de captura es `1024/fs` más el tiempo de lectura por el puerto serie.
