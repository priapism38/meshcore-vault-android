package io.github.thatsfguy.meshcore.android.platform

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

internal fun hasRadioNetworkPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
