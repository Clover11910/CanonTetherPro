package com.canon.tetherpro

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import java.io.File

class PresetManager(private val context: Context) {

    private val presetFile = File(context.filesDir, "user_presets.json")
    private val lutDir = File(context.filesDir, "luts").apply { mkdirs() }

    val builtInIds = setOf("original", "warm_film", "portrait_soft", "bw_dramatic", "cool_cine")

    private val defaultPresets = listOf(
        PhotoPreset(id = "original", name = "Gốc"),
        PhotoPreset(
            id = "warm_film", name = "Film Ấm",
            exposure = 0.12f, contrast = 1.12f, highlights = -0.25f,
            shadows = 0.2f, clarity = 0.15f, saturation = 0.92f, temperature = 0.12f
        ),
        PhotoPreset(
            id = "portrait_soft", name = "Chân Dung",
            exposure = 0.15f, contrast = 1.05f, highlights = -0.2f,
            shadows = 0.3f, clarity = -0.15f, saturation = 1.05f, temperature = 0.05f, tint = 0.03f
        ),
        PhotoPreset(
            id = "bw_dramatic", name = "Trắng Đen",
            contrast = 1.32f, highlights = -0.15f, shadows = -0.1f,
            clarity = 0.45f, saturation = 0.0f
        ),
        PhotoPreset(
            id = "cool_cine", name = "Điện Ảnh",
            exposure = -0.1f, contrast = 1.22f, highlights = -0.35f,
            shadows = 0.15f, clarity = 0.25f, saturation = 0.85f, temperature = -0.12f
        )
    )

    fun loadPresets(): MutableList<PhotoPreset> {
        val list = defaultPresets.toMutableList()
        if (!presetFile.exists()) return list
        runCatching {
            val arr = JSONArray(presetFile.readText())
            for (i in 0 until arr.length()) list.add(PhotoPreset.fromJson(arr.getJSONObject(i)))
        }
        return list
    }

    fun saveCustomPreset(preset: PhotoPreset) {
        val userOnly = loadUserOnlyPresets()
        userOnly.add(preset)
        persist(userOnly)
    }

    fun deletePreset(id: String) {
        val userOnly = loadUserOnlyPresets().filter { it.id != id }
        persist(userOnly)
    }

    fun importCubePreset(uri: Uri, presetName: String): PhotoPreset? {
        val destFile = File(lutDir, "lut_${System.currentTimeMillis()}.cube")
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output -> input.copyTo(output) }
        } ?: return null

        val newPreset = PhotoPreset(name = presetName, cubeLutPath = destFile.absolutePath)
        saveCustomPreset(newPreset)
        return newPreset
    }

    private fun loadUserOnlyPresets(): MutableList<PhotoPreset> {
        val list = mutableListOf<PhotoPreset>()
        if (!presetFile.exists()) return list
        runCatching {
            val arr = JSONArray(presetFile.readText())
            for (i in 0 until arr.length()) list.add(PhotoPreset.fromJson(arr.getJSONObject(i)))
        }
        return list
    }

    private fun persist(presets: List<PhotoPreset>) {
        val arr = JSONArray()
        presets.forEach { arr.put(it.toJson()) }
        presetFile.writeText(arr.toString())
    }
}