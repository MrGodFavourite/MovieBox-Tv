package com.lagradost.cloudstream3

import com.google.gson.Gson
import com.moviebox.tv.backend.NetworkModule

val USER_AGENT: String = NetworkModule.CHROME_UA

object CloudStreamGson {
    val gson: Gson = Gson()
}
