package com.kotlin.kegelai.kegelai

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonObject

object KegelActionLoader {

    fun loadFromAssets(context: Context, fileName: String): KegelAction? {
        return try {
            val json = context.assets.open(fileName).bufferedReader().use { it.readText() }
            Gson().fromJson(json, KegelAction::class.java)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
