package com.dergoogler.mmrl.ui.activity

import android.view.WindowManager

abstract class TerminalActivity : MMRLComponentActivity() {
    override val windowFlags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
}
