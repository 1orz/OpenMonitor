package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AppInfoResolverEntryPoint {
    fun appInfoResolver(): AppInfoResolver
}

fun Context.appInfoResolver(): AppInfoResolver =
    EntryPointAccessors.fromApplication(
        applicationContext,
        AppInfoResolverEntryPoint::class.java,
    ).appInfoResolver()
