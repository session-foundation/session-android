package org.thoughtcrime.securesms.util

import android.content.Context

/**
 * Returns when this app was first installed on the device, in milliseconds since the epoch. Updating
 * the app keeps the time, but uninstalling and installing it again resets it.
 */
fun Context.appFirstInstallTime(): Long =
    packageManager.getPackageInfo(packageName, 0).firstInstallTime
