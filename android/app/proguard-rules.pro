# Reglas ProGuard/R8 del proyecto.

# usb-serial-for-android descubre e instancia los drivers por reflexión:
# conservar todas las clases del driver para que R8 no las elimine ni renombre.
-keep class com.hoho.android.usbserial.driver.** { *; }
-keep class com.hoho.android.usbserial.util.** { *; }
