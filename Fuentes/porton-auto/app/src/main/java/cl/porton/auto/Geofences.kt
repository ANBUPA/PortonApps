package cl.porton.auto

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices

/**
 * Registro de las 4 geocercas. El sistema operativo las vigila por nosotros:
 * usa wifi, antenas de celular y acelerómetro antes de tocar el GPS, así que el
 * costo de batería es mínimo comparado con pedir ubicación cada N minutos.
 */
object Geofences {

    const val ID_HOME = "home_zone"       // zona amplia: salir de aquí = estoy afuera
    const val ID_PARKED = "parked_zone"   // zona chica en la casa: entrar = llegué / salir = voy saliendo
    const val ID_GATE_IN = "gate_in"      // portón de entrada
    const val ID_GATE_OUT = "gate_out"    // portón de salida
    const val ID_APPROACH = "approach_zone" // zona grande alrededor del portón de entrada: arma el vigía de entrada

    private fun client(ctx: Context): GeofencingClient =
        LocationServices.getGeofencingClient(ctx.applicationContext)

    fun pendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx.applicationContext, GeofenceReceiver::class.java)
            .setAction(GeofenceReceiver.ACTION_GEOFENCE)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags = flags or PendingIntent.FLAG_MUTABLE
        }
        return PendingIntent.getBroadcast(ctx.applicationContext, 1001, intent, flags)
    }

    private fun fence(
        id: String,
        lat: Double,
        lng: Double,
        radius: Float,
        transitions: Int
    ): Geofence = Geofence.Builder()
        .setRequestId(id)
        .setCircularRegion(lat, lng, radius)
        .setExpirationDuration(Geofence.NEVER_EXPIRE)
        .setTransitionTypes(transitions)
        // Pequeño retardo para evitar disparos por rebote de señal.
        .setNotificationResponsiveness(5_000)
        .build()

    @SuppressLint("MissingPermission")
    fun register(
        ctx: Context,
        onError: ((String) -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        if (!Store.isConfigured(ctx)) {
            onError?.invoke("Falta configuración")
            onDone?.invoke()
            return
        }

        val enter = Geofence.GEOFENCE_TRANSITION_ENTER
        val exit = Geofence.GEOFENCE_TRANSITION_EXIT

        val list = listOf(
            fence(ID_HOME, Store.homeLat(ctx), Store.homeLng(ctx), Store.homeRadius(ctx), enter or exit),
            fence(ID_PARKED, Store.homeLat(ctx), Store.homeLng(ctx), Store.parkedRadius(ctx), enter or exit),
            fence(ID_GATE_IN, Store.inLat(ctx), Store.inLng(ctx), Store.inRadius(ctx), enter),
            fence(ID_GATE_OUT, Store.outLat(ctx), Store.outLng(ctx), Store.outRadius(ctx), enter),
            // Con el teléfono bloqueado Android puede tardar en ubicarte: una
            // zona grande se detecta con tiempo de sobra para armar el vigía.
            fence(ID_APPROACH, Store.inLat(ctx), Store.inLng(ctx), Store.APPROACH_RADIUS_M, enter or exit)
        )

        val request = GeofencingRequest.Builder()
            // Sin disparo inicial: INITIAL_TRIGGER_ENTER haría que se llame al
            // portón al guardar la configuración estando cerca. El estado de
            // partida (ADENTRO/AFUERA) lo elige el usuario en la pantalla.
            .setInitialTrigger(0)
            .addGeofences(list)
            .build()

        client(ctx).removeGeofences(pendingIntent(ctx)).addOnCompleteListener {
            client(ctx).addGeofences(request, pendingIntent(ctx))
                .addOnSuccessListener {
                    Store.markRegistered(ctx)
                    Store.log(ctx, "Geocercas registradas (${list.size})")
                }
                .addOnFailureListener { e ->
                    Store.clearRegistered(ctx)
                    Store.log(ctx, "Error registrando geocercas: ${e.message}")
                    onError?.invoke(e.message ?: "error desconocido")
                }
                .addOnCompleteListener { onDone?.invoke() }
        }
    }

    fun unregister(ctx: Context) {
        client(ctx).removeGeofences(pendingIntent(ctx))
        Store.clearRegistered(ctx)
        Store.log(ctx, "Geocercas eliminadas")
    }
}
