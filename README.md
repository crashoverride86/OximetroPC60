# ASISMED E.I.R.L. — Monitor de funciones vitales (Android)

App Android que funciona como un **monitor de funciones vitales**. Se conecta sola y al mismo
tiempo a un oxímetro y a un tensiómetro por Bluetooth, y muestra todo en una sola pantalla.

| Equipo | Datos |
|---|---|
| Oxímetro **Heal Force POD-1W / Creative PC-60NW-1** | SpO2, FC, PI, onda de pulso y curva de saturación |
| Tensiómetro **Yuwell YE630CR** u otro con Bluetooth estándar de presión arterial (0x1810) | PA sistólica/diastólica, PAM, pulso y avisos |

## Funciones
- **Conexión automática y simultánea.** La primera vez vincula los equipos por su nombre y luego
  se reconecta sola con cada uno. El oxímetro se conecta al poner el dedo y el tensiómetro al terminar cada medición.
- **SpO2 y FC** en grande. La SpO2 cambia a amarillo bajo 94 % y a rojo bajo 90 %.
- **Pletismografía** y **curva de saturación y FC** de hasta 10 minutos.
- **Botón MEDIR PA:** deja el monitor esperando el resultado. Presiona START en el tensiómetro y,
  al terminar, la PA se actualiza sola con un aviso sonoro.
  *El protocolo estándar no permite inflar el brazalete desde el celular.*
- Clasificación orientativa de la PA, avisos (pulso irregular, movimiento, brazalete flojo) e historial guardado.
- **CSV** con oximetría y presión arterial para compartir por WhatsApp o correo.
- **Diagnóstico** con todo el tráfico Bluetooth de ambos equipos.

## Compilar
Cada cambio en `main` compila el APK en GitHub Actions; se descarga desde **Artifacts**.
El APK tiene una firma fija, así que las versiones nuevas se instalan encima.
Para compilar localmente, abre la carpeta en Android Studio y presiona Run.

## Protocolos
- **PC-60NW-1** (módulo `KRK_SPP`, servicio `FFB0`): no transmite hasta recibir `AA 55 0F 03 84 01 57`
  en `FFB2`. Los paquetes `AA 55 0F len tipo …` llevan CRC-8 Maxim. Tipo `01` = SpO2, FC (2 bytes) y PI×10.
- **Tensiómetro:** Blood Pressure Service estándar. `2A35` es la medición (SFLOAT IEEE-11073 con fecha, pulso
  y estado) y `2A36` la presión del brazalete.

| Archivo | Función |
|---|---|
| `MainActivity.kt` | Pantalla del monitor, conexión simultánea, PA, CSV |
| `BleScanner.kt` | Búsqueda continua para reconectar los equipos |
| `BleOximeter.kt` | Conexión GATT de un equipo (una instancia por equipo) |
| `Pc60Parser.kt` | Protocolo del oxímetro |
| `BloodPressure.kt` | Protocolo estándar de presión arterial |
| `WaveView.kt` / `TrendView.kt` | Onda de pulso y curva de saturación |

⚠️ Uso referencial. No es un dispositivo médico certificado ni reemplaza la evaluación médica.
