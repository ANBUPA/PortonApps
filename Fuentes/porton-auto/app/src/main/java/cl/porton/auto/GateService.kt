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
 *  3. Hacer el "vigía": seguimiento GPS frecuente y acotado en tiempo hacia un
 *     portón. Las geocercas solas avisan tarde con el teléfono bloqueado (en
 *     un trayecto corto Android puede no ubicarte hasta que ya estás en el
 *     portón), así que el vigía mide la distancia de verdad.
 *
 *     - Vigía de ENTRADA: se arma al entrar a la zona de aproximación (o a la
 *       del condominio) estando AFUERA. Llama al estar a menos del radio del
 *       portón de entrada.
 *     - Vigía de SALIDA: se arma al alejarse del estacionamiento estando
 *       ADENTRO. Llama al estar a menos de la distancia de disparo de salida.
 */
class GateService : Service() {

    companion object {
        private const val CHANNEL_STATUS = "porton_status"
        private const val NOTIF_ID = 42

        const val ACTION_START = "cl.porton.auto.START"
        const val ACTION_CALL = "cl.porton.auto.CALL"
        const val ACTION_ARM_WATCH = "cl.porton.auto.ARM_WATCH"
        const val ACTION_DISARM_WATCH = "cl.porton.auto.DISARM_WATCH"

        const val EXTRA_GATE = "gate"
        const val EXTRA_REASON = "reason"
        const val EXTRA_FORCE = "force"
        const val EXTRA_AUTO = "auto"

        /** Cuánto tiempo vigila antes de rendirse. */
        private const val WATCH_TIMEOUT_MS = 15 * 60 * 1000L
        private const val WATCH_INTERVAL_MS = 5_000L

        /** Lecturas con peor precisión que esto se descartan. */
        private const val MAX_ACCURACY_M = 40f

        /**
         * Si el estacionamiento queda a menos de (disparo de salida + este
         * margen) del portón de salida, estar detenido cerca del portón no
         * prueba que vas saliendo: se exige haberse acercado.
         */
        private const val PARKED_MARGIN_M = 30f
        /** Cuánto hay que acercarse en ese caso, respecto de la lectura más lejana. */
        private const val MIN_APPROACH_M = 15f

        fun start(ctx: Context) = send(ctx, Intent(ctx, GateService::class.java).setAction(ACTION_START))

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, GateService::class.java))
        }

        /**
         * @param auto true si viene de una geocerca o del vigía. Una llamada
         *   automática cambia el estado (entrada -> ADENTRO, salida -> AFUERA).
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

        /** Arma el vigía hacia [gate] ([Store.GATE_IN] o [Store.GATE_OUT]). */
        fun armWatch(ctx: Context, gate: String) =
            send(ctx, Intent(ctx, GateService::class.java).setAction(ACTION_ARM_WATCH).putExtra(EXTRA_GATE, gate))

        /** Apaga el vigía si está vigilando [gate]; con null, cualquiera. */
        fun disarmWatch(ctx: Context, gate: String? = null) =
            send(ctx, Intent(ctx, GateService::class.java).setAction(ACTION_DISARM_WATCH).putExtra(EXTRA_GATE, gate))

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

    /** Portón que se está vigilando, o null si el vigía está apagado. */
    private var watchGate: String? = null
    /** Distancia más lejana medida en este vigía (para saber si nos acercamos). */
    private var maxDistance = 0f
    private var lastDistance: Float? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            onWatchLocation(loc)
        }
    }

    private val timeoutRunnable = Runnable {
        Store.log(this, "Vigía de ${Caller.label(watchGate ?: Store.GATE_OUT)} agotado por tiempo, se apaga")
        stopWatch()
    }

    override fun onCreate() {
        super.onCreate()
        fused = LocationServices.getFusedLocationProviderClient(this)
        // Si Android mató el proceso con el vigía armado, ese seguimiento ya no existe.
        Store.setWatchGate(this, null)
        createChannels()
        goForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CALL -> {
                val gate = intent.getStringExtra(EXTRA_GATE) ?: Store.GATE_IN
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "manual"
                val force = intent.getBooleanExtra(EXTRA_FORCE, false)
                val auto = intent.getBooleanExtra(EXTRA_AUTO, false)
                doCall(gate, reason, force, auto)
            }
            ACTION_ARM_WATCH -> startWatch(intent.getStringExtra(EXTRA_GATE) ?: Store.GATE_OUT)
            ACTION_DISARM_WATCH -> {
                val gate = intent.getStringExtra(EXTRA_GATE)
                if (gate == null || gate == watchGate) stopWatch() else goForeground()
            }
            else -> goForeground()
        }

        // Una prueba manual con la app desactivada no debe dejar el servicio vivo.
        if (!Store.isEnabled(this) && watchGate == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopWatch(updateNotification = false)
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Llamada al portón
    // ------------------------------------------------------------------

    private fun doCall(gate: String, reason: String, force: Boolean, auto: Boolean) {
        Caller.call(this, gate, reason, force, auto)
        // Pase lo que pase (llamó, avisó o estaba en cooldown) el vigía de ese
        // portón ya cumplió.
        if (gate == watchGate) stopWatch() else goForeground()
    }

    // ------------------------------------------------------------------
    // Vigía
    // ------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startWatch(gate: String) {
        if (watchGate == gate) return
        if (!Store.isConfigured(this)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Store.log(this, "Vigía: falta permiso de ubicación precisa")
            return
        }
        if (watchGate != null) stopWatch(updateNotification = false)

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, WATCH_INTERVAL_MS)
            .setMinUpdateIntervalMillis(WATCH_INTERVAL_MS / 2)
            .setMinUpdateDistanceMeters(3f)
            .setWaitForAccurateLocation(false)
            .build()

        try {
            fused.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
            watchGate = gate
            maxDistance = 0f
            lastDistance = null
            Store.setWatchGate(this, gate)
            handler.removeCallbacks(timeoutRunnable)
            handler.postDelayed(timeoutRunnable, WATCH_TIMEOUT_MS)
            Store.log(this, "Vigía de ${Caller.label(gate)} activo (cada ${WATCH_INTERVAL_MS / 1000}s)")
            goForeground()
        } catch (e: Exception) {
            Store.log(this, "No se pudo activar el vigía: ${e.message}")
        }
    }

    private fun stopWatch(updateNotification: Boolean = true) {
        handler.removeCallbacks(timeoutRunnable)
        if (watchGate != null) {
            fused.removeLocationUpdates(locationCallback)
            watchGate = null
        }
        maxDistance = 0f
        lastDistance = null
        Store.setWatchGate(this, null)
        if (updateNotification) goForeground()
    }

    private fun onWatchLocation(loc: Location) {
        val gate = watchGate ?: return
        val label = Caller.label(gate)

        // El vigía de salida solo tiene sentido ADENTRO y el de entrada AFUERA.
        val inside = Store.isInside(this)
        if ((gate == Store.GATE_OUT && !inside) || (gate == Store.GATE_IN && inside)) {
            stopWatch()
            return
        }

        val distance = distanceTo(loc, gate)
        val acc = if (loc.hasAccuracy()) "±${loc.accuracy.toInt()} m" else "±? m"
        val speed = if (loc.hasSpeed()) "%.1f m/s".format(loc.speed) else "? m/s"

        if (loc.hasAccuracy() && loc.accuracy > MAX_ACCURACY_M) {
            Store.log(this, "Vigía $label: ${distance.toInt()} m $acc $speed (descartada por precisión)")
            goForeground(lastDistance)
            return
        }

        maxDistance = maxOf(maxDistance, distance)
        lastDistance = distance
        Store.log(this, "Vigía $label: ${distance.toInt()} m $acc $speed")

        if (shouldCall(gate, distance)) {
            Store.log(this, "A ${distance.toInt()} m del portón de $label: llamo")
            doCall(gate, "vigía de ${label.lowercase()}", force = false, auto = true)
        } else {
            goForeground(distance)
        }
    }

    private fun shouldCall(gate: String, distance: Float): Boolean {
        if (gate == Store.GATE_IN) {
            // Igual que la geocerca del portón de entrada: estando AFUERA,
            // llegar a su radio basta.
            return distance <= Store.inRadius(this)
        }
        val trigger = Store.outTriggerMeters(this)
        if (distance > trigger) return false
        // Si el estacionamiento queda lejos del portón, estar cerca del portón
        // ya prueba que vas saliendo, aunque estés detenido esperando que abra.
        val parkedToGate = meters(Store.homeLat(this), Store.homeLng(this), Store.outLat(this), Store.outLng(this))
        if (parkedToGate >= trigger + PARKED_MARGIN_M) return true
        // Estacionamiento al lado del portón: exige haberse acercado.
        return distance <= maxDistance - MIN_APPROACH_M
    }

    private fun distanceTo(loc: Location, gate: String): Float =
        if (gate == Store.GATE_IN) meters(loc.latitude, loc.longitude, Store.inLat(this), Store.inLng(this))
        else meters(loc.latitude, loc.longitude, Store.outLat(this), Store.outLng(this))

    private fun meters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val out = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, out)
        return out[0]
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
        val watching = watchGate?.let { "vigilando ${Caller.label(it).lowercase()}" }
        val detail = when {
            watching != null && distance != null -> "$state · $watching (${distance.toInt()} m)"
            watching != null -> "$state · $watching"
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
