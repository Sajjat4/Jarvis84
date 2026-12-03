package com.jarvis.assistant.network

import com.jarvis.assistant.automation.network.NetworkRecoveryManager
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttpClient provider so all HTTP callers reuse a single ConnectionPool,
 * Dispatcher thread pool, and TLS/DNS session cache instead of spawning 16+ separate pools.
 */
object HttpClientProvider {

    private val sharedPool: ConnectionPool by lazy {
        ConnectionPool(8, 5, TimeUnit.MINUTES)
    }

    val baseClient: OkHttpClient by lazy {
        NetworkRecoveryManager.registerConnectionPoolReset("HttpClientProvider") {
            evictAll()
        }
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun newBuilder(): OkHttpClient.Builder = baseClient.newBuilder()

    fun evictAll() {
        runCatching { sharedPool.evictAll() }
        runCatching { baseClient.connectionPool.evictAll() }
    }
}
