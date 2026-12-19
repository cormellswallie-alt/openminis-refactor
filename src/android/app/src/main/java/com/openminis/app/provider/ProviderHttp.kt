package com.openminis.app.provider

import com.openminis.app.network.NetworkMonitor
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** Providers are short-lived. Reuse the TLS socket factory (part of OkHttp's
 * address match), dispatcher and network-monitor pool. No per-account state,
 * interceptors, cookies or credentials belong here. */
internal object ProviderHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .connectionPool(NetworkMonitor.sharedLLMConnectionPool)
        .build()
}
