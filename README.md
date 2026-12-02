# Oxímetro PC-60NW — App Android

App para conectarse por Bluetooth (BLE) al oxímetro de dedo **Heal Force POD-1W / Creative PC-60NW**
y ver en tiempo real:

- **SpO2 (%)**: en amarillo si es menor de 94 y en rojo si es menor de 90
- **Pulso (lpm)**
- **PI (índice de perfusión)**
- **Onda de pulso**
- Registro de una medición por segundo, con mínimo, máximo y promedio, que se puede **compartir como CSV**
  por WhatsApp, correo, etc.
- Botón **"Ver datos crudos"** para revisar los bytes que manda el equipo.

Funciona desde Android 6 en adelante. No usa librerías externas.

---

## Opción A: compilar con Android Studio (recomendado)

1. Instala **Android Studio** desde https://developer.android.com/studio
2. *File → Open* y elige la carpeta `OximetroPC60`.
3. Espera a que termine la sincronización de Gradle. La primera vez descarga varias cosas.
4. En el celular, activa *Opciones de desarrollador → Depuración USB* y conéctalo por cable.
5. Presiona **Run ▶**. La app queda instalada.

Para obtener un archivo APK y pasarlo a otros celulares, usa *Build → Build APK(s)*.
El archivo queda en `app/build/outputs/apk/debug/app-debug.apk`.

## Opción B: compilar en GitHub sin instalar nada

1. Crea un repositorio en GitHub y sube el contenido de esta carpeta, incluida `.github/`.
2. Entra a la pestaña **Actions**. El flujo "Compilar APK" corre solo y tarda unos 3 a 5 minutos.
3. Abre la ejecución terminada y descarga **OximetroPC60-apk** (es un .zip con el APK).
4. Pasa el APK al celular e instálalo. Tendrás que aceptar *instalar apps de origen desconocido*.

---

## Uso

1. Abre la app y presiona **Buscar**. Acepta los permisos de Bluetooth.
2. **Pon el dedo en el oxímetro** para encenderlo, porque solo se anuncia por Bluetooth cuando está encendido.
3. En la lista aparece marcado con ★, normalmente como `PC-60NW...` o `POD...`. Tócalo.
4. El ícono inalámbrico del oxímetro queda fijo en azul y los valores empiezan a aparecer.

> No emparejes el oxímetro desde los ajustes de Bluetooth del celular. La conexión se hace solo desde la app.
> Si la app ViHealth está abierta, ciérrala, porque el equipo acepta una sola conexión a la vez.

## Cómo funciona (protocolo)

La app se suscribe a **todas** las características BLE con notificación del equipo, así que funciona
con los distintos módulos Bluetooth que usan estos oxímetros. Los datos llegan en paquetes:

```
AA 55 | token | largo | tipo | datos... | CRC
tipo 0x01 → SpO2, Pulso (2 bytes), PI×10
tipo 0x02 → 5 muestras de la onda (0–127)
```

Ejemplo: `AA 55 0F 08 01 61 4B 00 2E ...` → SpO2 97 %, pulso 75, PI 4.6

El decodificador está en `Pc60Parser.kt`. Si tu lote manda otro formato y los números no aparecen,
toca **"Ver datos crudos"** con el dedo puesto y comparte esas líneas para ajustar el decodificador.

## Archivos

| Archivo | Qué hace |
|---|---|
| `BleOximeter.kt` | Busca, conecta y activa las notificaciones BLE |
| `Pc60Parser.kt` | Decodifica los paquetes del oxímetro |
| `WaveView.kt` | Dibuja la onda de pulso |
| `MainActivity.kt` | Pantalla, permisos, registro y CSV |

⚠️ Esta app es de uso personal o educativo y no es un dispositivo médico certificado.
