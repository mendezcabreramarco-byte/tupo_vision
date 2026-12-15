package com.keonyrus.tupovision

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Looper
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved places (the two homes, plus anything the user asks to remember) and the "take me home"
 * tools: walking guidance street by street, and public transport through Google Maps with an
 * alert when the destination is close.
 */
object Places {
  private const val PREFS = "places"
  private const val KEY = "list"

  class Spot(val name: String, val address: String, val lat: Double, val lon: Double, val home: Boolean)

  private fun text(description: String) =
      JSONObject().put("type", "STRING").put("description", description)

  private fun fn(name: String, description: String, vararg params: Pair<String, String>): JSONObject {
    val obj = JSONObject().put("name", name).put("description", description)
    if (params.isNotEmpty()) {
      val props = JSONObject()
      val required = JSONArray()
      for ((key, desc) in params) {
        props.put(key, text(desc))
        required.put(key)
      }
      obj.put(
          "parameters",
          JSONObject().put("type", "OBJECT").put("properties", props).put("required", required),
      )
    }
    return obj
  }

  val declarations: JSONArray
    get() =
        JSONArray()
            .put(
                fn(
                    "go_home",
                    "Call this when the user says take me home or similar. It returns which home " +
                        "is nearest, how far it is and a suggested way to get there. Then ask " +
                        "how they want to go (walking, public transport) or recommend the " +
                        "quickest, and wait for the answer.",
                )
            )
            .put(
                fn(
                    "walk_to",
                    "Starts walking guidance, street by street, to a place. Use place \"home\" " +
                        "for the user's home. The phone speaks each turn when they get near it.",
                    "place" to "home, a saved place name, or an address with the city",
                )
            )
            .put(
                fn(
                    "transit_to",
                    "Public transport to a place. Opens Google Maps with the transit route and " +
                        "starts the arrival alerts. Use place \"home\" for the user's home.",
                    "place" to "home, a saved place name, or an address with the city",
                )
            )
            .put(
                fn(
                    "save_place",
                    "Remembers a place under a name, for example work or the doctor.",
                    "name" to "Short name",
                    "address" to "Address with the city",
                )
            )
            .put(
                fn(
                    "save_home",
                    "Saves one of the user's homes, when they say this is their home or give " +
                        "their home address. Then read back the address it returns so they can " +
                        "confirm it is right. Saving a home with an existing name replaces it.",
                    "name" to "Short name, for example Casa or Casa de verano",
                    "address" to "Home address with the city",
                )
            )
            .put(fn("list_places", "Lists the saved places."))
            .put(
                fn(
                    "nearby_stops",
                    "Public transport stops near the user right now, with the lines that stop " +
                        "there when the map knows them. Call it whenever the user asks about " +
                        "buses, trams, trains or which stop to take, and after transit_to.",
                )
            )
            .put(
                fn(
                    "where_am_i",
                    "Where the user is right now: street, number and town, how accurate the " +
                        "position is, and how far each home is. Call it whenever they ask " +
                        "where they are, what street this is, or how far they are from home.",
                )
            )

  private fun prefs(context: Context) =
      context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun toJson(s: Spot) =
      JSONObject()
          .put("name", s.name)
          .put("address", s.address)
          .put("lat", s.lat)
          .put("lon", s.lon)
          .put("home", s.home)

  private fun load(context: Context): MutableList<Spot> {
    val raw = prefs(context).getString(KEY, null)
    // Homes are personal data: they live only on the phone, saved by voice with save_home,
    // never in the source code.
    if (raw == null) return mutableListOf()
    val out = mutableListOf<Spot>()
    val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
    for (i in 0 until arr.length()) {
      val o = arr.optJSONObject(i) ?: continue
      out.add(
          Spot(
              o.optString("name"),
              o.optString("address"),
              o.optDouble("lat"),
              o.optDouble("lon"),
              o.optBoolean("home"),
          )
      )
    }
    return out
  }

  private fun save(context: Context, list: List<Spot>) {
    val arr = JSONArray()
    list.forEach { arr.put(toJson(it)) }
    prefs(context).edit().putString(KEY, arr.toString()).apply()
  }

  /** A fix older than this is not good enough to answer "where am I". */
  private const val FRESH_MS = 60_000L

  @Volatile private var lastFix: Location? = null
  private var watching = false
  // The permission held when the watch started: if the user upgrades to precise mid-run, the
  // watch is rebuilt so the GPS joins in without restarting the conversation.
  private var watchedPrecision = ""
  private val watcher =
      LocationListener { fix ->
        val best = lastFix
        if (best == null || fix.time >= best.time) lastFix = fix
      }

  /**
   * Keeps a recent position coming in. Without this the app only ever sees whatever fix some
   * other app happened to leave behind, which goes stale and never comes back.
   */
  @SuppressLint("MissingPermission")
  @Synchronized
  fun watch(context: Context) {
    val now = precision(context)
    if (watching && watchedPrecision == now) return
    val lm =
        context.applicationContext.getSystemService(LocationManager::class.java) ?: return
    if (watching) runCatching { lm.removeUpdates(watcher) }
    var started = false
    // FUSED is the system's best mix of GPS, wifi and cell; the others cover phones without it.
    for (provider in
        listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER,
        )) {
      try {
        if (lm.isProviderEnabled(provider)) {
          lm.requestLocationUpdates(provider, 5000L, 5f, watcher, Looper.getMainLooper())
          started = true
        }
      } catch (e: Exception) {
        // The other provider may still work.
      }
    }
    watching = started
    watchedPrecision = now
  }

  @Synchronized
  fun unwatch(context: Context) {
    if (!watching) return
    val lm = context.applicationContext.getSystemService(LocationManager::class.java)
    runCatching { lm?.removeUpdates(watcher) }
    watching = false
    lastFix = null
  }

  /** "fine", "coarse" or "none": the location permission the app actually holds right now. */
  fun precision(context: Context): String {
    val app = context.applicationContext
    val granted = { name: String ->
      app.checkSelfPermission(name) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    return when {
      granted(android.Manifest.permission.ACCESS_FINE_LOCATION) -> "fine"
      granted(android.Manifest.permission.ACCESS_COARSE_LOCATION) -> "coarse"
      else -> "none"
    }
  }

  /** True when the phone has a provider switched on at all. */
  fun locationOn(context: Context): Boolean {
    val lm =
        context.applicationContext.getSystemService(LocationManager::class.java) ?: return false
    return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).any {
      runCatching { lm.isProviderEnabled(it) }.getOrDefault(false)
    }
  }

  /** The best position known right now, however old. Switches the watching on as a side effect. */
  @SuppressLint("MissingPermission")
  fun here(context: Context): Location? {
    val app = context.applicationContext
    watch(app)
    val lm = app.getSystemService(LocationManager::class.java) ?: return lastFix
    val candidates = mutableListOf<Location>()
    lastFix?.let { candidates.add(it) }
    for (provider in
        listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )) {
      runCatching { lm.getLastKnownLocation(provider) }.getOrNull()?.let { candidates.add(it) }
    }
    return candidates.maxByOrNull { it.time }
  }

  /** True when [spot] was measured recently enough to answer with. */
  fun isFresh(spot: Location?): Boolean =
      spot != null && System.currentTimeMillis() - spot.time < FRESH_MS

  private fun distance(here: Location, s: Spot): Float {
    val out = FloatArray(1)
    Location.distanceBetween(here.latitude, here.longitude, s.lat, s.lon, out)
    return out[0]
  }

  private fun nearestHome(context: Context): Spot? {
    val homes = load(context).filter { it.home }
    val here = here(context) ?: return homes.firstOrNull()
    return homes.minByOrNull { distance(here, it) }
  }

  @Suppress("DEPRECATION")
  private fun geocode(context: Context, query: String, nearby: Boolean = true): Spot? {
    if (!Geocoder.isPresent()) return null
    val here = if (nearby) here(context) else null
    val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
    val matches =
        runCatching {
              if (here != null) {
                geocoder.getFromLocationName(
                    query,
                    5,
                    here.latitude - 0.5,
                    here.longitude - 0.5,
                    here.latitude + 0.5,
                    here.longitude + 0.5,
                )
              } else {
                geocoder.getFromLocationName(query, 5)
              }
            }
            .getOrNull()
    val best =
        matches?.minByOrNull { a ->
          if (here == null) 0f
          else {
            val out = FloatArray(1)
            Location.distanceBetween(here.latitude, here.longitude, a.latitude, a.longitude, out)
            out[0]
          }
        } ?: return null
    return Spot(query, best.getAddressLine(0) ?: query, best.latitude, best.longitude, false)
  }

  private fun resolve(context: Context, query: String): Spot? {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return null
    val homeWords = listOf("home", "casa", "mi casa", "hogar", "thuis", "naar huis")
    if (homeWords.any { q == it || q.endsWith(" $it") }) return nearestHome(context)
    val saved = load(context).firstOrNull { it.name.lowercase().let { n -> n.contains(q) || q.contains(n) } }
    return saved ?: geocode(context, query)
  }

  private fun error(message: String) = JSONObject().put("error", message)

  @Suppress("DEPRECATION")
  private fun addressAt(context: Context, lat: Double, lon: Double): android.location.Address? {
    if (!Geocoder.isPresent()) return null
    return runCatching {
          Geocoder(context.applicationContext, Locale.getDefault()).getFromLocation(lat, lon, 1)
        }
        .getOrNull()
        ?.firstOrNull()
  }

  /** The street the phone is on right now, or an empty string. */
  fun streetAt(context: Context, lat: Double, lon: Double): String {
    val match = addressAt(context, lat, lon) ?: return ""
    val street = match.thoroughfare ?: return ""
    val number = match.subThoroughfare
    return if (number.isNullOrBlank()) street else "$street $number"
  }

  /** Waits for the phone to find itself. Runs on a tool thread, never on the screen's thread. */
  private fun awaitFix(context: Context, millis: Long): Location? {
    watch(context)
    val until = System.currentTimeMillis() + millis
    while (System.currentTimeMillis() < until) {
      val fix = lastFix
      if (isFresh(fix)) return fix
      try {
        Thread.sleep(500L)
      } catch (e: InterruptedException) {
        return null
      }
    }
    return if (isFresh(lastFix)) lastFix else null
  }

  private fun whereAmI(context: Context): JSONObject {
    val app = context.applicationContext
    if (!locationOn(app)) {
      return error("location is switched off on the phone; ask the user to turn it on")
    }
    // Android grants location in two steps, and only the exact one is useful on foot. With the
    // approximate grant the GPS is off limits to the app and fixes are kilometres wide, which the
    // user hears as "I cannot find your exact position": the cause must be said out loud.
    when (precision(app)) {
      "none" ->
          return error(
              "the app has no location permission at all. Tell the user to open Android " +
                  "settings, Apps, Tupo Vision, Permissions, Location, and allow it while " +
                  "using the app.",
          )
      "coarse" ->
          return error(
              "Android only gives this app the APPROXIMATE position (kilometres wide), because " +
                  "'precise location' is switched off for it. Tell the user plainly: in Android " +
                  "settings, Apps, Tupo Vision, Permissions, Location, switch ON 'Use precise " +
                  "location'. Until then you cannot say where they are.",
          )
      else -> Unit
    }
    var spot = here(app)
    if (!isFresh(spot)) {
      // An old fix would be a lie, so wait a few seconds for the phone to find itself.
      spot = awaitFix(app, 8000L)
    }
    if (spot == null) {
      // Keep looking in the background and speak up as soon as it works.
      Thread {
            val late = awaitFix(app, 40000L)
            if (late == null) {
              Engine.tripAlert(
                  "The phone still cannot find where the user is. Say so plainly, and say it " +
                      "works better outdoors or beside a window, away from tall buildings."
              )
            } else {
              Engine.tripAlert("The phone has found the position now. Tell them, and offer to say where they are.")
            }
          }
          .apply {
            isDaemon = true
            start()
          }
      return JSONObject()
          .put("result", "still looking")
          .put(
              "note",
              "Tell the user the phone has not found them yet, that you are still looking and " +
                  "that it works better outdoors. Then wait quietly: a message will come as " +
                  "soon as it works. Do not call this tool again until then.",
          )
    }
    val fix: Location = spot
    val result = JSONObject()
    val match = addressAt(context, fix.latitude, fix.longitude)
    if (match != null) {
      val street = match.thoroughfare
      val number = match.subThoroughfare
      if (!street.isNullOrBlank()) {
        result.put("street", if (number.isNullOrBlank()) street else "$street $number")
      }
      match.locality?.let { result.put("town", it) }
      match.getAddressLine(0)?.let { result.put("address", it) }
    }
    result.put("accuracy_metres", fix.accuracy.toInt())
    result.put("fix_age_seconds", ((System.currentTimeMillis() - fix.time) / 1000).toInt())
    val homes = JSONArray()
    load(context)
        .filter { it.home }
        .forEach { home ->
          val metres = distance(fix, home).toInt()
          homes.put(
              JSONObject()
                  .put("name", home.name)
                  .put("metres", metres)
                  .put("walking_minutes", (metres * 1.3 / 75).toInt().coerceAtLeast(1)),
          )
        }
    result.put("homes", homes)
    return result.put(
        "note",
        "Say the street and the number if there is one, then the town, then how far the " +
            "nearest home is and how long it would take on foot. Then offer the ways to get " +
            "there: on foot with walk_to, or by public transport with transit_to. If " +
            "accuracy_metres is large or fix_age_seconds is over 60, say the position may be " +
            "off by some metres.",
    )
  }

  /** Returns null when the tool name is not one of ours. */
  fun handle(context: Context, name: String, args: JSONObject): JSONObject? =
      when (name) {
        "go_home" -> goHome(context)
        "walk_to" -> walkTo(context, args.optString("place"))
        "transit_to" -> transitTo(context, args.optString("place"))
        "save_place" -> savePlace(context, args.optString("name"), args.optString("address"))
        "save_home" ->
            savePlace(context, args.optString("name"), args.optString("address"), home = true)
        "where_am_i" -> whereAmI(context)
        "nearby_stops" -> {
          val spot = here(context)
          if (spot == null) error("the phone has no location yet; wait a moment and try again")
          else Transit.nearbyStops(spot)
        }
        "list_places" -> {
          val arr = JSONArray()
          load(context).forEach { arr.put(JSONObject().put("name", it.name).put("address", it.address)) }
          JSONObject().put("places", arr)
        }
        else -> null
      }

  private fun goHome(context: Context): JSONObject {
    val home =
        nearestHome(context)
            ?: return error(
                "no home is saved yet. Ask the user for their home address with the city, then " +
                    "call save_home with it and read back the address it returns.",
            )
    val here = here(context)
    val result = JSONObject().put("home", home.name).put("address", home.address)
    if (here == null) {
      return result.put(
          "note",
          "The phone has no location yet. Ask the user how they want to go and say it may take a moment.",
      )
    }
    val metres = distance(here, home).toInt()
    // A walker covers about 75 metres a minute, and streets are longer than the straight line.
    val walkMinutes = (metres * 1.3 / 75).toInt().coerceAtLeast(1)
    result.put("metres_in_straight_line", metres).put("walking_minutes_estimate", walkMinutes)
    val advice =
        when {
          metres > 60000 -> "Far away: this is another city or island, so the user is probably not close enough to travel there now. Check with them."
          walkMinutes <= 25 -> "Walking is probably quickest."
          else -> "Public transport is probably quicker than walking."
        }
    return result.put("suggestion", advice)
  }

  private fun walkTo(context: Context, place: String): JSONObject {
    val wanted = place.ifBlank { "home" }
    val spot = resolve(context, wanted) ?: return error("could not find that place; ask for a more exact name")
    return WalkGuide.start(context, spot.name, spot.lat, spot.lon)
  }

  private fun transitTo(context: Context, place: String): JSONObject {
    val app = context.applicationContext
    val wanted = place.ifBlank { "home" }
    val spot = resolve(app, wanted) ?: return error("could not find that place; ask for a more exact name")
    if (!locationOn(app)) {
      return error("location is switched off on the phone; ask the user to turn it on")
    }
    var me = here(app)
    if (!isFresh(me)) me = awaitFix(app, 8000L)
    if (me == null) {
      return error("the phone has not found the user yet; say you are still looking and that it works better outdoors")
    }
    val from: Location = me
    val plan = Journey.plan(from.latitude, from.longitude, spot.lat, spot.lon)
    val watch = TripGuard.start(app, spot.address) { Engine.tripAlert(it) }
    return JSONObject()
        .put("destination", spot.name)
        .put("address", spot.address)
        .put("journey", plan)
        .put("nearby_stops", Transit.nearbyStops(from))
        .put("arrival_alerts", if (watch.has("error")) watch.optString("error") else "on")
        .put(
            "note",
            "Say this now, without waiting to be asked: read the best option in journey step " +
                "by step, slowly. The times in journey come from the timetable. In the " +
                "Netherlands nearby_stops also carries the real minutes until the next " +
                "departures at each stop: when a stop there matches the one they must board " +
                "at, give those minutes instead and say they are live. The phone will warn " +
                "them by voice and vibration as they get near the destination. Offer to read " +
                "the display at the stop with the camera when they arrive.",
        )
  }

  private fun savePlace(
      context: Context,
      name: String,
      address: String,
      home: Boolean = false,
  ): JSONObject {
    if (name.isBlank() || address.isBlank()) return error("a name and an address are needed")
    // A home may be on another island, so it is looked up anywhere, not only near the user.
    val spot = geocode(context, address, nearby = !home) ?: return error("could not find that address")
    val list = load(context)
    list.removeAll { it.name.equals(name, ignoreCase = true) && it.home == home }
    list.add(Spot(name, spot.address, spot.lat, spot.lon, home))
    save(context, list)
    return JSONObject()
        .put("result", if (home) "home saved" else "saved")
        .put("name", name)
        .put("address", spot.address)
  }
}
