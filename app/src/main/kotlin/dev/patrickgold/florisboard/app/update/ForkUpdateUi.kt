/*
 * Copyright (C) 2021-2025 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing:
 * software distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.app.update

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.patrickgold.florisboard.R
import kotlinx.coroutines.launch
import org.florisboard.lib.compose.stringRes

/**
 * Automatic gate: runs on every foreground return, but the checker itself enforces the
 * 48-hour throttle and stamps only completed checks, so an ordinary resume costs one
 * preference read and nothing else. A version the user skipped is never auto-offered.
 */
@Composable
fun ForkUpdateHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var offer by remember { mutableStateOf<ForkUpdateChecker.CheckResult.Offer?>(null) }
    var busy by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && offer == null && !busy) {
                scope.launch {
                    val result = ForkUpdateChecker.check(context, force = false)
                    if (result is ForkUpdateChecker.CheckResult.Offer && !result.skippedByUser) {
                        offer = result
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    offer?.let { current ->
        ForkUpdateDialog(
            release = current.release,
            busy = busy,
            onUpdate = {
                busy = true
                scope.launch {
                    try {
                        ForkUpdateChecker.downloadAndInstall(context, current.release)
                    } catch (e: Exception) {
                        // Silent by design here: the manual row in About shows failures with
                        // a retry path; dismissing returns to the quiet 48-hour gate.
                    }
                    busy = false
                    offer = null
                }
            },
            onLater = { offer = null },
            onSkip = {
                ForkUpdateChecker.markSkipped(context, current.release.versionCode)
                offer = null
            },
        )
    }
}

@Composable
fun ForkUpdateDialog(
    release: ForkUpdatePolicy.LatestForkRelease,
    busy: Boolean,
    onUpdate: () -> Unit,
    onLater: () -> Unit,
    onSkip: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onLater() },
        title = { Text(stringRes(R.string.fork_update__title)) },
        text = {
            Text(
                if (busy) {
                    stringRes(R.string.fork_update__downloading)
                } else {
                    stringRes(R.string.fork_update__dialog_message)
                        .replace("{version}", release.versionName)
                }
            )
        },
        confirmButton = {
            Row {
                TextButton(onClick = onSkip, enabled = !busy) {
                    Text(stringRes(R.string.fork_update__action_skip_version))
                }
                TextButton(onClick = onUpdate, enabled = !busy) {
                    Text(stringRes(R.string.fork_update__action_update))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onLater, enabled = !busy) {
                Text(stringRes(R.string.fork_update__action_later))
            }
        },
    )
}
