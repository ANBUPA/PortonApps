# Portón Auto

App Android que llama sola al número que abre el portón cuando te vas acercando.
Dos portones separados: uno para entrar y otro para salir, cada uno con su número.

## Cómo funciona (y por qué así)

La idea original era pedir ubicación cada 5 o 10 minutos e ir acortando el
intervalo al acercarse. Esta app no hace eso, porque Android ya trae algo mejor:
la **API de Geofencing**. Le registras un punto y un radio, y el sistema
operativo te despierta cuando cruzas el borde. Internamente usa wifi, antenas de
celular y el acelerómetro antes de encender el GPS, así que el gasto de batería
es de otro orden de magnitud comparado con un timer propio pidiendo GPS.

### El problema de distinguir entrada de salida

La ubicación sola no sirve para saber si estás llegando o saliendo: los dos
portones y tu casa están en el mismo barrio. Lo que define la intención es de
dónde venías. La app mantiene un estado `ADENTRO / AFUERA` con cuatro geocercas:

| Geocerca | Centro | Radio por defecto | Qué hace |
|---|---|---|---|
| `home_zone` | tu casa | 300 m | Al **salir** → estado AFUERA |
| `parked_zone` | tu casa | 60 m | Al **entrar** → estado ADENTRO. Al **salir** → arma el vigía de salida |
| `gate_in` | portón de entrada | 150 m | Al entrar → si estoy AFUERA, llama al número de entrada |
| `gate_out` | portón de salida | 150 m | Al entrar → si estoy ADENTRO, llama al número de salida y pasa a AFUERA |

`home_zone` es más grande que `gate_in`, así que al llegar se cruza primero. Por
eso entrar a `home_zone` **no** cambia el estado: si lo hiciera, bloquearía la
llamada de entrada que viene un momento después.

### El vigía de salida

Si tu portón de salida queda a menos de 100 m de donde estacionas, tu auto ya
está *dentro* de la geocerca `gate_out` cuando te subes, y una geocerca no
dispara un evento de ENTRADA si nunca saliste. Para ese caso la app usa tu idea
original, pero activada por movimiento en vez de por reloj: al salir de
`parked_zone` arranca un seguimiento de alta precisión cada 8 segundos y llama
cuando estás a menos de X metros del portón **y acercándote**: exige dos
lecturas seguidas en que la distancia baje al menos 3 m, descarta lecturas con
precisión peor que 25 m (GPS bajo techo) y las que indican que el auto está
detenido. Así no dispara estando estacionado al lado. Se apaga solo a los 12
minutos o al colocar la llamada.

Además, cuando la app llama sola al portón de entrada pasa el estado a ADENTRO
(sin esperar a la geocerca chica de la casa, que a veces no detecta la llegada)
y durante 5 minutos ignora los eventos de salida, para que rozar el portón de
salida al entrar no abra ese portón.

Lo mismo al salir: cuando la app llama sola al portón de salida pasa el estado
a AFUERA (sin esperar a alejarse 300 m del condominio) y durante 2 minutos
ignora el portón de entrada, para que rozarlo al salir no lo abra. Así, si
vuelves al rato por algo que se te olvidó, la llamada de entrada funciona.

## Límites que conviene saber antes

- **10 metros no es posible.** El radio mínimo confiable de una geocerca es de
  100 a 150 m. Igual juega a favor: el portón ya está abierto cuando llegas.
- **La llamada automática en segundo plano es la parte frágil.** La app intenta
  tres caminos en orden: `TelecomManager.placeCall()` (el que funciona desde
  segundo plano), un `Intent.ACTION_CALL`, y si ambos fallan una notificación a
  pantalla completa para que la abras con un toque. Pruébalo en tu teléfono.
- **Xiaomi, Huawei, Oppo, Samsung** matan apps en segundo plano con reglas
  propias. Hay que fijar la app en memoria y quitarle la optimización de batería
  (botón en la pantalla 4), o deja de funcionar a los días sin avisar.
- **Las geocercas se pierden al reiniciar el teléfono.** La app las vuelve a
  registrar con un `BootReceiver`, pero en algunos equipos hay que abrir la app
  una vez después de prenderlo.
- **Si el portón valida el número que llama**, no hay problema. Si en cambio
  depende de un tono o de que la llamada dure cierto tiempo, esto no basta.

## Compilar el APK

### Opción A — GitHub Actions (sin instalar nada)

1. Haz push a la rama `main` del repositorio (o córrelo a mano desde
   **Actions** → *Build APK* → *Run workflow*).
2. El workflow está en `.github/workflows/build.yml`, en la raíz del
   repositorio, y compila esta carpeta (`Fuentes/porton-auto`).
3. Entra a la pestaña **Actions** → el último run → **Artifacts** →
   `porton-auto-debug-apk`.
4. Descarga el ZIP en el teléfono, descomprime e instala el `app-debug.apk`
   (hay que permitir "instalar apps de orígenes desconocidos").

### Opción B — Android Studio

Abre la carpeta, deja que sincronice Gradle, conecta el teléfono con depuración
USB y aprieta Run. La primera sincronización descarga el SDK que falte.

El APK es *debug*, firmado con la llave de depuración: se instala sin problema
pero no sirve para publicar en Play Store.

## Calibración, paso a paso

1. Instala, abre, dale **Pedir permisos**. En ubicación elige **Permitir todo el
   tiempo** (Android la pide en una segunda pantalla aparte; sin eso no funciona
   con el teléfono bloqueado).
2. **Quitar optimización de batería**.
3. Párate donde estacionas → *Usar mi ubicación actual* en la sección 1.
4. Párate en el portón de entrada → *Usar mi ubicación actual* en la sección 2.
   Pon el número al que llamas hoy. Si el número necesita un `#`, escríbelo tal
   cual.
5. Lo mismo en el portón de salida, sección 3.
6. Radios: deja 150 m en los portones. "Disparo salida" 60 m. Cooldown 120 s
   (evita que llame dos veces si la señal rebota en el borde de la geocerca).
7. **Guardar y activar**.
8. Prueba primero con los botones *Llamar entrada* / *Llamar salida*: eso
   confirma lo más importante, que tu teléfono deja llamar sin tocar la pantalla.
9. Después prueba en terreno. El **Registro de eventos** al final de la pantalla
   muestra cada cruce de geocerca con hora; es donde vas a ver por qué no
   disparó, si no dispara.

Los botones *Forzar ADENTRO / AFUERA* sirven para probar sin tener que salir del
barrio: fuerzan el estado a mano.

## Ajustes finos

- **Dispara muy tarde**: sube el radio del portón a 200 m.
- **Dispara cuando solo pasas por la calle de al lado**: baja el radio a 120 m y
  sube el cooldown.
- **No dispara al salir**: revisa en el registro si apareció "armo vigía de
  salida". Si no, tu `parked_zone` es muy grande; bájala a 40 m.
- **Llama dos veces**: sube el cooldown a 300 s.

## Archivos

```
app/src/main/java/cl/porton/auto/
  Store.kt            configuración y estado en SharedPreferences
  Caller.kt           coloca la llamada (o deja el aviso para tocar)
  Geofences.kt        registro de las 4 geocercas
  GeofenceReceiver.kt máquina de estados ADENTRO/AFUERA y decisión de llamar
  GateService.kt      servicio en primer plano, llamada y vigía de salida
  BootReceiver.kt     re-registro después de reiniciar
  MainActivity.kt     pantalla de configuración, permisos y pruebas
```
