package com.tpstreams.player.download

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.lifecycle.Lifecycle
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class NotificationPermissionFragment : Fragment() {

    private var onPermissionRequestComplete: (() -> Unit)? = null
    private var pendingPermissionRequest = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Android can run the foreground download service with notifications denied.
        onPermissionRequestComplete?.invoke()
        if (isAdded) {
            parentFragmentManager.beginTransaction().remove(this).commit()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        if (pendingPermissionRequest) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun requestPermission(callback: () -> Unit) {
        onPermissionRequestComplete = callback
        
        if (isAdded && lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            pendingPermissionRequest = true
        }
    }

    companion object {
        private const val TAG = "NotificationPermissionFragment"

        fun request(activity: FragmentActivity, callback: () -> Unit) {
            val fragment = NotificationPermissionFragment()

            activity.supportFragmentManager.beginTransaction()
                .add(fragment, TAG)
                .commit()

            fragment.requestPermission(callback)
        }
    }
}
