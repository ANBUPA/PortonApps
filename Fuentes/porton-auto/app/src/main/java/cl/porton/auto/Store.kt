package cl.porton.auto

import android.content.Context
import android.content.SharedPreferences

/**
 * Configuración y estado persistente. Todo vive en SharedPreferences para que
 * el receiver de geofencing y el servicio lean lo mismo sin pasar datos por Intent.
 */
object Store {

    private const val PREFS = "porton_prefs"

    // Configuración
    private const val K_ENABLED = "enabled"
    private const val K_HOME_LAT = "home_lat"
    private const val K_HOME_LNG = "home_lng"
    private const val K_HOME_RADIUS = "home_radius"
    private const val K_PARKED_RADIUS = "parked_radius"

    private const val K_IN_LAT = "in_lat"
    private const val K_IN_LNG = "in_lng"
    private const val K_IN_RADIUS = "in_radius"
    private const val K_IN_PHONE = "in_phone"

    private const val K_OUT_LAT = "out_lat"
    private const val K_OUT_LNG = "out_lng"
    private const val K_OUT_RADIUS = "out_radius"
    private const val K_OUT_PHONE = "out_phone"
    private const val K_OUT_TRIGGER = "out_trigger"

    private const val K_COOLDOWN = "cooldown_s"

    // Estado
    private const val K_INSIDE = "state_inside"
    private const val K_LAST_IN = "last_call_in"
    private const val K_LAST_OUT = "last_call_out"
    private const val K_LAST_AUTO_ENTRY = "last_auto_entry"
    private const val K_LAST_AUTO_EXIT = "last_auto_exit"
    private const val K_LAST_REGISTER = "last_register"
    private const val K_WATCH = "watch_gate"
    /** Clave de la versión 1.1 (solo había vigía de salida); se borra al usarla. */
    private const val K_ARMED_OLD = "exit_armed"
    private const val K_LOG = "log"

    const val GATE_IN = "in"
    const val GATE_OUT = "out"

    /**
     * Después de una llamada automática de ENTRADA se ignoran los eventos de
     * salida durante este tiempo: al entrar es normal cruzar la geocerca del
     * portón de salida, y no queremos que eso dispare una llamada de salida.
     */
    const val ENTRY_GRACE_MS = 5 * 60 * 1000L

    /**
     * Después de una llamada automática de SALIDA se ignora el portón de entrada
     * durante este tiempo: al salir se puede rozar su geocerca. Es más corto que
     * [ENTRY_GRACE_MS] para que, si vuelves por algo que se te olvidó, la llamada
     * de entrada funcione.
     */
    const val EXIT_GRACE_MS = 2 * 60 * 1000L

    /**
     * Radio de la zona de aproximación, centrada en el portón de entrada. Grande
     * a propósito: con el teléfono bloqueado Android puede tardar en notar que
     * entraste, y aun así queda tiempo para armar el vigía de entrada.
     */
    const val APPROACH_RADIUS_M = 1500f

    /** Líneas que guarda el registro. El vigía anota cada lectura. */
    private const val LOG_MAX_LINES = 250

    private fun p(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Las coordenadas se guardan como String para no perder precisión ni mostrar
     * basura como -33.45678710937500. Las versiones anteriores las guardaban como
     * Float: se siguen leyendo.
     */
    private fun getCoord(ctx: Context, key: String): Double =
        when (val v = p(ctx).all[key]) {
            is String -> v.toDoubleOrNull() ?: 0.0
            is Float -> v.toDouble()
            else -> 0.0
        }

    // ---------- Configuración ----------

    fun isEnabled(ctx: Context) = p(ctx).getBoolean(K_ENABLED, false)
    fun setEnabled(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean(K_ENABLED, v).apply()

    fun homeLat(ctx: Context) = getCoord(ctx, K_HOME_LAT)
    fun homeLng(ctx: Context) = getCoord(ctx, K_HOME_LNG)
    fun homeRadius(ctx: Context) = p(ctx).getFloat(K_HOME_RADIUS, 300f)
    fun parkedRadius(ctx: Context) = p(ctx).getFloat(K_PARKED_RADIUS, 60f)

    fun inLat(ctx: Context) = getCoord(ctx, K_IN_LAT)
    fun inLng(ctx: Context) = getCoord(ctx, K_IN_LNG)
    fun inRadius(ctx: Context) = p(ctx).getFloat(K_IN_RADIUS, 150f)
    fun inPhone(ctx: Context): String = p(ctx).getString(K_IN_PHONE, "") ?: ""

    fun outLat(ctx: Context) = getCoord(ctx, K_OUT_LAT)
    fun outLng(ctx: Context) = getCoord(ctx, K_OUT_LNG)
    fun outRadius(ctx: Context) = p(ctx).getFloat(K_OUT_RADIUS, 150f)
    fun outPhone(ctx: Context): String = p(ctx).getString(K_OUT_PHONE, "") ?: ""
    fun outTriggerMeters(ctx: Context) = p(ctx).getFloat(K_OUT_TRIGGER, 60f)

    fun cooldownSeconds(ctx: Context) = p(ctx).getInt(K_COOLDOWN, 120)

    fun saveConfig(
        ctx: Context,
        homeLat: Double, homeLng: Double, homeRadius: Float, parkedRadius: Float,
        inLat: Double, inLng: Double, inRadius: Float, inPhone: String,
        outLat: Double, outLng: Double, outRadius: Float, outPhone: String,
        outTrigger: Float, cooldown: Int
    ) {
        p(ctx).edit()
            .putString(K_HOME_LAT, homeLat.toString())
            .putString(K_HOME_LNG, homeLng.toString())
            .putFloat(K_HOME_RADIUS, homeRadius)
            .putFloat(K_PARKED_RADIUS, parkedRadius)
            .putString(K_IN_LAT, inLat.toString())
            .putString(K_IN_LNG, inLng.toString())
            .putFloat(K_IN_RADIUS, inRadius)
            .putString(K_IN_PHONE, inPhone)
            .putString(K_OUT_LAT, outLat.toString())
            .putString(K_OUT_LNG, outLng.toString())
            .putFloat(K_OUT_RADIUS, outRadius)
            .putString(K_OUT_PHONE, outPhone)
            .putFloat(K_OUT_TRIGGER, outTrigger)
            .putInt(K_COOLDOWN, cooldown)
            .apply()
    }

    fun isConfigured(ctx: Context): Boolean =
        homeLat(ctx) != 0.0 && inLat(ctx) != 0.0 && outLat(ctx) != 0.0 &&
            inPhone(ctx).isNotBlank() && outPhone(ctx).isNotBlank()

    // ---------- Estado ----------

    /** true = estoy dentro del condominio (pasé el portón de entrada). */
    fun isInside(ctx: Context) = p(ctx).getBoolean(K_INSIDE, false)
    fun setInside(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean(K_INSIDE, v).apply()

    /** Portón que vigila el vigía ([GATE_IN] o [GATE_OUT]), o null si está apagado. */
    fun watchGate(ctx: Context): String? = p(ctx).getString(K_WATCH, null)
    fun setWatchGate(ctx: Context, gate: String?) =
        p(ctx).edit().putString(K_WATCH, gate).remove(K_ARMED_OLD).apply()

    fun phoneFor(ctx: Context, gate: String) =
        if (gate == GATE_IN) inPhone(ctx) else outPhone(ctx)

    private fun lastCallKey(gate: String) = if (gate == GATE_IN) K_LAST_IN else K_LAST_OUT

    /** true si todavía no pasa el cooldown desde la última llamada a ese portón. */
    fun isInCooldown(ctx: Context, gate: String): Boolean {
        val last = p(ctx).getLong(lastCallKey(gate), 0L)
        val elapsed = System.currentTimeMillis() - last
        // elapsed < 0: el reloj se atrasó; no bloqueamos por eso.
        return elapsed in 0 until cooldownSeconds(ctx) * 1000L
    }

    /**
     * Marca el inicio del cooldown. Se llama antes de intentar la llamada, no
     * después: así un rebote de geocerca no repite el intento aunque la llamada
     * haya terminado en el aviso para tocar.
     */
    fun markCalled(ctx: Context, gate: String) =
        p(ctx).edit().putLong(lastCallKey(gate), System.currentTimeMillis()).apply()

    /** Marca una entrada automática: pasa a ADENTRO y abre el período de gracia. */
    fun markAutoEntry(ctx: Context) =
        p(ctx).edit()
            .putBoolean(K_INSIDE, true)
            .putLong(K_LAST_AUTO_ENTRY, System.currentTimeMillis())
            .putLong(K_LAST_AUTO_EXIT, 0L)
            .apply()

    /**
     * Marca una salida automática: pasa a AFUERA sin esperar a alejarse de la
     * zona del condominio, así volver al rato (por algo olvidado) vuelve a abrir
     * el portón de entrada.
     */
    fun markAutoExit(ctx: Context) =
        p(ctx).edit()
            .putBoolean(K_INSIDE, false)
            .putLong(K_LAST_AUTO_EXIT, System.currentTimeMillis())
            .putLong(K_LAST_AUTO_ENTRY, 0L)
            .apply()

    /** true si hace poco se llamó automáticamente al portón de entrada. */
    fun inEntryGrace(ctx: Context): Boolean {
        val elapsed = System.currentTimeMillis() - p(ctx).getLong(K_LAST_AUTO_ENTRY, 0L)
        return elapsed in 0 until ENTRY_GRACE_MS
    }

    /** true si hace poco se llamó automáticamente al portón de salida. */
    fun inExitGrace(ctx: Context): Boolean {
        val elapsed = System.currentTimeMillis() - p(ctx).getLong(K_LAST_AUTO_EXIT, 0L)
        return elapsed in 0 until EXIT_GRACE_MS
    }

    /** Al forzar el estado a mano se cierran los dos períodos de gracia. */
    fun clearGraces(ctx: Context) =
        p(ctx).edit()
            .putLong(K_LAST_AUTO_ENTRY, 0L)
            .putLong(K_LAST_AUTO_EXIT, 0L)
            .apply()

    // ---------- Registro de geocercas ----------

    /**
     * Abrir la app solo vuelve a registrar las geocercas si el último registro
     * tiene más de este tiempo. Registrar estando dentro del radio de un portón
     * hace que Android no avise la entrada a ese portón, así que abrir la app
     * cerca de los portones no debe registrar de nuevo cada vez.
     */
    const val REGISTER_MAX_AGE_MS = 12 * 60 * 60 * 1000L

    fun markRegistered(ctx: Context) =
        p(ctx).edit().putLong(K_LAST_REGISTER, System.currentTimeMillis()).apply()

    /** Fuerza un nuevo registro la próxima vez que se abra la app. */
    fun clearRegistered(ctx: Context) =
        p(ctx).edit().putLong(K_LAST_REGISTER, 0L).apply()

    /** true si nunca se registró, se perdió el registro o ya pasó [REGISTER_MAX_AGE_MS]. */
    fun registrationStale(ctx: Context): Boolean {
        val elapsed = System.currentTimeMillis() - p(ctx).getLong(K_LAST_REGISTER, 0L)
        return elapsed !in 0 until REGISTER_MAX_AGE_MS
    }

    // ---------- Log visible en la UI ----------

    fun log(ctx: Context, line: String) {
        val stamp = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        val old = p(ctx).getString(K_LOG, "") ?: ""
        val merged = ("[$stamp] $line\n" + old).lines().take(LOG_MAX_LINES).joinToString("\n")
        p(ctx).edit().putString(K_LOG, merged).apply()
    }

    fun readLog(ctx: Context): String = p(ctx).getString(K_LOG, "") ?: ""
    fun clearLog(ctx: Context) = p(ctx).edit().putString(K_LOG, "").apply()
}
