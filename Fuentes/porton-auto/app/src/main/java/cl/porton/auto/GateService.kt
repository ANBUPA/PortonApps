package cl.porton.auto

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/**
 * Servicio en primer plano. Cumple tres funciones:
 *  1. Mantener el proceso vivo (clave en Xiaomi/Huawei/Samsung, que matan apps).
 *  2. Colocar la llamada al portón (vía [Caller]).
 *  3. Hacer el "vigía de salida": seguimiento de alta precisión, acotado en
 *     tiempo, para el caso en que el portón de salida queda tan cerca de la
 *     casa que la geocerca nunca alcanza a generar un evento de ENTRADA.
 */
class GateService : Service() {

    companion object {
        private const val CHANNEL_STATUS = "porton_status"
        private const val NOTIF_ID = 42

        const val ACTION_START = "cl.porton.auto.START"
        const val ACTION_STOP = "cl.porton.auto.STOP"
        const val ACTION_CALL = "cl.porton.auto.CALL"
        const val ACTION_ARM_EXIT = "cl.porton.auto.ARM_EXIT"
        const val ACTION_DISARM_EXIT = "cl.porton.auto.DISARM_EXIT"

        const val EXTRA_GATE = "gate"
        const val EXTRA_REASON = "reason"
        const val EXTRA_FORCE = "force"
        const val EXTRA_AUTO = "auto"

        /** Cuánto tiempo vigila la ubicación de cerca antes de rendirse. */
        private const val WATCH_TIMEOUT_MS = 12 * 60 * 1000L
        private const val WATCH_INTERVAL_MS = 8_000L

        /** Lecturas con peor precisión que esto se descartan (GPS bajo techo). */
        private const val MAX_ACCURACY_M = 25f
        /** Cuánto tiene que bajar la distancia entre lecturas para contar como acercamiento. */
        private const val MIN_APPROACH_STEP_M = 3f
        /** Debajo de esta velocidad el auto se considera detenido (si el GPS la informa). */
        private const val MIN_SPEED_MPS = 1.5f
        /** Lecturas seguidas acercándose que se exigen antes de llamar. */
        private const val APPROACH_READINGS = 2

        fun start(ctx: Context) = send(ctx, Intent(ctx, GateService::class.java).setAction(ACTION_START))

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, GateService::class.java))
        }

        /**
         * @param auto true si viene de una geocerca o del vigía. Una llamada de
         *   entrada automática pasa el estado a ADENTRO.
         */
        fun callGate(ctx: Context, gate: String, reason: String, force: Boolean = false, auto: Boolean = false) {
            if (!hasLocationPermission(ctx)) {
                // Sin ubicación no se puede levantar un servicio de tipo "location"
                // (Android 14 lo cierra a la fuerza). Llamamos directo.
                Caller.call(ctx, gate, reason, force, auto)
                return
            }
            send(
                ctx,
                Intent(ctx, GateService::class.java)
                    .setAction(ACTION_CALL)
                    .putExtra(EXTRA_GATE, gate)
                    .putExtra(EXTRA_REASON, reason)
                    .putExtra(EXTRA_FORCE, force)
                    .putExtra(EXTRA_AUTO, auto)
            )
        }

        fun armExit(ctx: Context) =
            send(ctx, Intent(ctx, GateService::class.java).setAction(ACTION_ARM_EXIT))

        fun disarmExit(ctx: Context) =
            send(ctx, Intent(ctx, GateService::class.java).setAction(ACTION_DISARM_EXIT))

        fun hasLocationPermission(ctx: Context) =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        private fun send(ctx: Context, intent: Intent) {
            if (!hasLocationPermission(ctx)) {
                Store.log(ctx, "Falta permiso de ubicación: no se inicia el servicio")
                return
            }
            try {
                ContextCompat.startForegroundService(ctx.applicationContext, intent)
            } catch (e: Exception) {
                Store.log(ctx, "No se pudo iniciar el servicio: ${e.message}")
            }
        }
    }

    private lateinit var fused: FusedLocationProviderClient
    private val handler = Handler(Looper.getMainLooper())
    private var watching = false
    private var lastDistance: Float? = null
    private var approachStreak = 0

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            onExitWatchLocation(loc)
        }
    }

    private val timeoutRunnable = Runnable {
        Store.log(this, "Vigía de salida agotado por tiempo, se apaga")
        stopExitWatch()
    }

    override fun onCreate() {
        super.onCreate()
        fused = LocationServices.getFusedLocationProviderClient(this)
        // Si Android mató el proceso con el vigía armado, ese seguimiento ya no existe.
        Store.setExitArmed(this, false)
        createChannels()
        goForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopExitWatch(updateNotification = false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CALL -> {
                val gate = intent.getStringExtra(EXTRA_GATE) ?: Store.GATE_IN
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "manual"
                val force = intent.getBooleanExtra(EXTRA_FORCE, false)
                val auto = intent.getBooleanExtra(EXTRA_AUTO, false)
                doCall(gate, reason, force, auto)
            }
            ACTION_ARM_EXIT -> startExitWatch()
            ACTION_DISARM_EXIT -> stopExitWatch()
            else -> goForeground()
        }

        // Una prueba manual con la app desactivada no debe dejar el servicio vivo.
        if (!Store.isEnabled(this) && !watching) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopExitWatch(updateNotification = false)
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Llamada al portón
    // ------------------------------------------------------------------

    private fun doCall(gate: String, reason: String, force: Boolean, auto: Boolean) {
        Caller.call(this, gate, reason, force, auto)
        // Pase lo que pase (llamó, avisó o estaba en cooldown) el vigía ya cumplió.
        if (gate == Store.GATE_OUT) stopExitWatch() else goForeground()
    }

    // ------------------------------------------------------------------
    // Vigía de salida
    // ------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startExitWatch() {
        if (watching) return
        if (!Store.isConfigured(this)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Store.log(this, "Vigía de salida: falta permiso de ubicación precisa")
            return
        }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, WATCH_INTERVAL_MS)
            .setMinUpdateDistanceMeters(5f)
            .setWaitForAccurateLocation(false)
            .build()

        try {
            fused.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
            watching = true
            lastDistance = null
            approachStreak = 0
            Store.setExitArmed(this, true)
            handler.removeCallbacks(timeoutRunnable)
            handler.postDelayed(timeoutRunnable, WATCH_TIMEOUT_MS)
            Store.log(this, "Vigía de salida activo (cada ${WATCH_INTERVAL_MS / 1000}s)")
            goForeground()
        } catch (e: Exception) {
            Store.log(this, "No se pudo activar el vigía: ${e.message}")
        }
    }

    private fun stopExitWatch(updateNotification: Boolean = true) {
        handler.removeCallbacks(timeoutRunnable)
        if (watching) {
            fused.removeLocationUpdates(locationCallback)
            watching = false
        }
        lastDistance = null
        approachStreak = 0
        Store.setExitArmed(this, false)
        if (updateNotification) goForeground()
    }

    private fun onExitWatchLocation(loc: Location) {
        if (!Store.isInside(this)) {
            stopExitWatch()
            return
        }

        // Bajo techo el GPS salta decenas de metros: esas lecturas no sirven
        // para decidir si el auto se está moviendo.
        if (loc.hasAccuracy() && loc.accuracy > MAX_ACCURACY_M) {
            goForeground(lastDistance)
            return
        }

        val out = FloatArray(1)
        Location.distanceBetween(
            loc.latitude, loc.longitude,
            Store.outLat(this), Store.outLng(this),
            out
        )
        val distance = out[0]
        val previous = lastDistance
        lastDistance = distance

        // La primera lectura solo fija la referencia: no sabemos si nos acercamos.
        val stopped = loc.hasSpeed() && loc.speed < MIN_SPEED_MPS
        val approaching = previous != null && distance < previous - MIN_APPROACH_STEP_M && !stopped
        approachStreak = if (approaching) approachStreak + 1 else 0

        val trigger = Store.outTriggerMeters(this)
        if (distance <= trigger && approachStreak >= APPROACH_READINGS) {
            Store.log(this, "A ${distance.toInt()} m del portón de salida y acercándome")
            doCall(Store.GATE_OUT, "vigía de salida", force = false, auto = true)
        } else {
            goForeground(distance)
        }
    }

    // ------------------------------------------------------------------
    // Notificación persistente
    // ------------------------------------------------------------------

    private fun createChannels() {
        Caller.createChannel(this)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notifManager().createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Estado del portón", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notifManager() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun immutable(): Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun actionCall(gate: String, title: String, code: Int): NotificationCompat.Action {
        val pi = PendingIntent.getService(
            this, code,
            Intent(this, GateService::class.java)
                .setAction(ACTION_CALL)
                .putExtra(EXTRA_GATE, gate)
                .putExtra(EXTRA_REASON, "botón de notificación")
                .putExtra(EXTRA_FORCE, true),
            immutable()
        )
        return NotificationCompat.Action(R.drawable.ic_stat_gate, title, pi)
    }

    private fun goForeground(distance: Float? = null) {
        val inside = Store.isInside(this)
        val state = if (inside) "Adentro" else "Afuera"
        val detail = when {
            distance != null -> "$state · vigilando salida (${distance.toInt()} m)"
            watching -> "$state · vigilando salida"
            !Store.isEnabled(this) -> "Desactivado"
            else -> "$state · esperando geocerca"
        }

        val open = PendingIntent.getActivity(
            this, 60, Intent(this, MainActivity::class.java), immutable()
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_gate)
            .setContentTitle("Portón Auto")
            .setContentText(detail)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(actionCall(Store.GATE_IN, "Entrada", 61))
            .addAction(actionCall(Store.GATE_OUT, "Salida", 62))
            .build()

        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, notif,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                else 0
            )
        } catch (e: Exception) {
            // No debería pasar: send() ya revisó el permiso de ubicación.
            Store.log(this, "No se pudo pasar a primer plano: ${e.message}")
            stopSelf()
        }
    }
}
