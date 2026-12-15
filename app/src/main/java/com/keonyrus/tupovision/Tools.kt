package com.keonyrus.tupovision

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** Everything Gemini may ask the phone to do: the notebook, trip alerts and Google Maps. */
object Tools {
  private fun text(description: String) =
      JSONObject().put("type", "STRING").put("description", description)

  val declarations: JSONArray
    get() {
      val all = Notes.declarations
      val extra = Places.declarations
      for (i in 0 until extra.length()) all.put(extra.getJSONObject(i))
      all.put(
          JSONObject()
              .put("name", "set_destination")
              .put(
                  "description",
                  "Starts watching the phone's GPS for a trip. Call it when the user says where " +
                      "they are going, such as a stop, a station or an address. The phone then " +
                      "alerts the user as they get close.",
              )
              .put(
                  "parameters",
                  JSONObject()
                      .put("type", "OBJECT")
                      .put(
                          "properties",
                          JSONObject()
                              .put("place", text("The stop, station or address, with the city")),
                      )
                      .put("required", JSONArray().put("place")),
              ),
      )
      all.put(
          JSONObject()
              .put("name", "guide_mode_on")
              .put(
                  "description",
                  "Turns guide mode on, so from then on you speak up by yourself about what " +
                      "you see. Call it when the user asks for guide mode, or asks you to " +
                      "warn them about what is around them.",
              ),
      )
      all.put(
          JSONObject()
              .put("name", "guide_mode_off")
              .put(
                  "description",
                  "Turns guide mode off, so you only speak when spoken to. Call it as soon " +
                      "as the user asks you to stop commenting, to be quiet, to stop warning " +
                      "them, or says stop while guide mode is on.",
              ),
      )
      all.put(
          JSONObject()
              .put("name", "end_conversation")
              .put(
                  "description",
                  "Ends the conversation and stops listening. Call it only when the user " +
                      "clearly says goodbye or asks you to stop listening, such as adiós, " +
                      "hasta luego, deja de escuchar or apágate. Say a short goodbye first. " +
                      "Never call it for stop alone while guide mode is on: that means " +
                      "guide_mode_off.",
              ),
      )
      all.put(
          JSONObject()
              .put("name", "cancel_destination")
              .put("description", "Stops watching the trip, for example when the user got off."),
      )
      all.put(
          JSONObject()
              .put("name", "open_directions")
              .put(
                  "description",
                  "Opens Google Maps on the phone with directions to a place. Use it only when " +
                      "the user asks for directions.",
              )
              .put(
                  "parameters",
                  JSONObject()
                      .put("type", "OBJECT")
                      .put(
                          "properties",
                          JSONObject()
                              .put("place", text("Where to go"))
                              .put("mode", text("walking, transit, driving or bicycling")),
                      )
                      .put("required", JSONArray().put("place")),
              ),
      )
      return all
    }

  fun handle(context: Context, name: String, args: JSONObject): JSONObject =
      when (name) {
        "set_destination" ->
            TripGuard.start(context, args.optString("place")) { Engine.tripAlert(it) }
        "cancel_destination" -> TripGuard.stop()
        "guide_mode_on" -> {
          Engine.setGuideMode(true)
          JSONObject().put("result", "guide mode is on").put("note", "Say it is on.")
        }
        "guide_mode_off" -> {
          Engine.setGuideMode(false)
          JSONObject()
              .put("result", "guide mode is off")
              .put("note", "Say it is off and that you will only speak when asked.")
        }
        "end_conversation" -> {
          Engine.endByVoice()
          JSONObject().put("result", "the conversation ends in a moment")
        }
        "open_directions" ->
            openDirections(context, args.optString("place"), args.optString("mode"))
        else -> Places.handle(context, name, args) ?: Notes.handle(context, name, args)
      }

  private fun openDirections(context: Context, place: String, mode: String): JSONObject {
    if (place.isBlank()) return JSONObject().put("error", "no place was given")
    val travel =
        when (mode.lowercase()) {
          "walking",
          "driving",
          "bicycling" -> mode.lowercase()
          else -> "transit"
        }
    val uri =
        Uri.parse(
            "https://www.google.com/maps/dir/?api=1&destination=" +
                Uri.encode(place) +
                "&travelmode=" +
                travel,
        )
    val intent =
        Intent(Intent.ACTION_VIEW, uri)
            .setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
      context.startActivity(intent)
      JSONObject().put("result", "Google Maps is open on the phone")
    } catch (e: Exception) {
      JSONObject().put("error", "could not open Google Maps")
    }
  }
}
