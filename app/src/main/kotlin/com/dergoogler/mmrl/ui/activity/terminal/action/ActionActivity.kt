package com.dergoogler.mmrl.ui.activity.terminal.action

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import com.dergoogler.mmrl.platform.model.ModId
import com.dergoogler.mmrl.platform.model.ModId.Companion.getModId
import com.dergoogler.mmrl.platform.model.ModId.Companion.isNullOrEmpty
import com.dergoogler.mmrl.platform.model.ModId.Companion.putModId
import com.dergoogler.mmrl.ui.activity.TerminalActivity
import com.dergoogler.mmrl.ui.activity.setBaseContent
import com.dergoogler.mmrl.viewmodel.ActionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ActionActivity : TerminalActivity() {
    private val viewModel by viewModels<ActionViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        Log.d(TAG, "onCreate")
        super.onCreate(savedInstanceState)

        val modId = intent.getModId()

        if (modId.isNullOrEmpty()) {
            finish()
        } else {
            Log.d(TAG, "onCreate: $modId")
            if (savedInstanceState?.getBoolean("operationStarted") == true) viewModel.restoreInterrupted()
            viewModel.launchOperation { viewModel.runAction(modId) }
        }

        setBaseContent {
            ActionScreen(viewModel)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("operationStarted", viewModel.operationStarted)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (isFinishing) viewModel.cancelOperation()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ActionActivity"

        fun start(
            context: Context,
            modId: ModId,
        ) {
            val intent =
                Intent(context, ActionActivity::class.java)
                    .apply {
                        putModId(modId)
                    }

            context.startActivity(intent)
        }
    }
}
