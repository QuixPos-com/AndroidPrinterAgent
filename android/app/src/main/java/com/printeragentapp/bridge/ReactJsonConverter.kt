package com.printeragentapp.bridge

import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import org.json.JSONArray
import org.json.JSONObject

internal object ReactJsonConverter {

    fun toWritableMap(jsonObject: JSONObject): WritableMap {
        val map = Arguments.createMap()
        val keys = jsonObject.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (val value = jsonObject.opt(key)) {
                null, JSONObject.NULL -> map.putNull(key)
                is Boolean -> map.putBoolean(key, value)
                is Int -> map.putInt(key, value)
                is Long -> map.putDouble(key, value.toDouble())
                is Double -> map.putDouble(key, value)
                is String -> map.putString(key, value)
                is JSONObject -> map.putMap(key, toWritableMap(value))
                is JSONArray -> map.putArray(key, toWritableArray(value))
                else -> map.putString(key, value.toString())
            }
        }
        return map
    }

    fun toWritableArray(jsonArray: JSONArray): WritableArray {
        val array = Arguments.createArray()
        for (i in 0 until jsonArray.length()) {
            when (val value = jsonArray.opt(i)) {
                null, JSONObject.NULL -> array.pushNull()
                is Boolean -> array.pushBoolean(value)
                is Int -> array.pushInt(value)
                is Long -> array.pushDouble(value.toDouble())
                is Double -> array.pushDouble(value)
                is String -> array.pushString(value)
                is JSONObject -> array.pushMap(toWritableMap(value))
                is JSONArray -> array.pushArray(toWritableArray(value))
                else -> array.pushString(value.toString())
            }
        }
        return array
    }

    fun toTrimmedStringList(array: ReadableArray): List<String> {
        val list = ArrayList<String>(array.size())
        for (i in 0 until array.size()) {
            val item = array.getString(i)?.trim().orEmpty()
            if (item.isNotEmpty()) {
                list.add(item)
            }
        }
        return list
    }

    fun buildAgentEventPayload(type: String, data: Any?): WritableMap {
        return Arguments.createMap().apply {
            putString("type", type)
            when (data) {
                is JSONObject -> putMap("data", toWritableMap(data))
                is JSONArray -> putArray("data", toWritableArray(data))
                is String -> putString("data", data)
                is Boolean -> putBoolean("data", data)
                is Int -> putInt("data", data)
                is Double -> putDouble("data", data)
            }
        }
    }
}
