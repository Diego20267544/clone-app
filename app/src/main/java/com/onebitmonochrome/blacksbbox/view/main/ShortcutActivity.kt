package com.onebitmonochrome.blacksbbox.view.main

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.widget.Toast
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.view.vpn.VpnActivity
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.VpnLockGuard


class ShortcutActivity:AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pkg = intent.getStringExtra("pkg")
        val userID = intent.getIntExtra("userId",0)

        if (pkg != null && VpnLockGuard.isLocked(this, pkg, userID) && !VpnLockGuard.isVpnActive(this)) {
            Toast.makeText(this, R.string.vpn_lock_blocked_title, Toast.LENGTH_LONG).show()
            VpnActivity.start(this)
            finish()
            return
        }

        lifecycleScope.launch {
            BlackBoxCore.get().launchApk(pkg,userID)
            finish()
        }
    }
}