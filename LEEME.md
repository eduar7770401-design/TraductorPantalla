# Traductor de Pantalla (Android) — Inglés → Español

App con burbuja flotante: tocas la burbuja y la traducción aparece encima del texto en inglés de cualquier app.
El OCR y la traducción se hacen en el propio teléfono (Google ML Kit). Solo la primera vez necesita internet
para descargar el traductor inglés-español (~30 MB).

## Cómo instalarla en tu celular

1. Instala **Android Studio** (gratis): https://developer.android.com/studio
2. Descomprime `TraductorPantalla.zip` y en Android Studio elige **File → Open** → la carpeta `TraductorPantalla`.
   Espera a que termine "Gradle sync" (la primera vez descarga cosas, tarda unos minutos).
   Si Android Studio ofrece actualizar el "Android Gradle Plugin", puedes aceptar.
3. En tu celular activa las **Opciones de desarrollador**:
   Ajustes → Acerca del teléfono → toca 7 veces "Número de compilación".
   Luego en Opciones de desarrollador activa **Depuración USB**.
4. Conecta el celular por USB, acepta el aviso de depuración y pulsa el botón ▶ **Run** en Android Studio.
   La app se instala y se abre.

### Generar un APK para instalar sin cable
Build → Build App Bundle(s) / APK(s) → **Build APK(s)**. El archivo queda en
`app/build/outputs/apk/debug/app-debug.apk`. Pásalo al celular y ábrelo
(tendrás que permitir "instalar apps desconocidas").

## Uso
1. Abre la app y pulsa **Activar burbuja**.
2. Acepta: notificaciones → "Mostrar sobre otras apps" (vuelve y pulsa otra vez) → "Grabar/transmitir pantalla"
   (en Android 14+ elige **pantalla completa**).
3. Ve a cualquier app con texto en inglés y toca la burbuja azul.
4. Toca fuera de las cajas para cerrar. Toca una caja para ver el texto original.
   El botón inferior copia toda la traducción.
- Arrastra la burbuja para moverla. **Mantenla presionada** para apagarla (o usa "Apagar" en la notificación).

## Notas
- Android 8.0 o superior.
- Android muestra un ícono de "grabando pantalla" mientras la burbuja está activa: es normal, la app no guarda nada.
- Apps con protección (bancos, Netflix, etc.) salen en negro en la captura y no se pueden traducir.
