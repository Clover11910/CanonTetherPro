package com.canon.tetherpro

import org.json.JSONObject
import java.util.UUID

data class PhotoPreset(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val exposure: Float = 0f,       // -2.0 .. +2.0 EV
    val contrast: Float = 1.0f,     // 0.4 .. 1.6
    val highlights: Float = 0f,     // -1.0 .. +1.0
    val shadows: Float = 0f,        // -1.0 .. +1.0
    val clarity: Float = 0f,        // -1.0 .. +1.0
    val saturation: Float = 1.0f,   // 0.0 .. 2.0
    val temperature: Float = 0f,    // -0.3 .. +0.3
    val tint: Float = 0f,           // -0.3 .. +0.3
    val cubeLutPath: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("exposure", exposure.toDouble())
        put("contrast", contrast.toDouble())
        put("highlights", highlights.toDouble())
        put("shadows", shadows.toDouble())
        put("clarity", clarity.toDouble())
        put("saturation", saturation.toDouble())
        put("temperature", temperature.toDouble())
        put("tint", tint.toDouble())
        put("cubeLutPath", cubeLutPath ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(obj: JSONObject): PhotoPreset = PhotoPreset(
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.getString("name"),
            exposure = obj.optDouble("exposure", 0.0).toFloat(),
            contrast = obj.optDouble("contrast", 1.0).toFloat(),
            highlights = obj.optDouble("highlights", 0.0).toFloat(),
            shadows = obj.optDouble("shadows", 0.0).toFloat(),
            clarity = obj.optDouble("clarity", 0.0).toFloat(),
            saturation = obj.optDouble("saturation", 1.0).toFloat(),
            temperature = obj.optDouble("temperature", 0.0).toFloat(),
            tint = obj.optDouble("tint", 0.0).toFloat(),
            cubeLutPath = if (obj.isNull("cubeLutPath")) null else obj.optString("cubeLutPath")
        )
    }
}