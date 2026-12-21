package com.v2ray.ang.ui.mobile.main.component

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/** Only update display time while its lifecycle is visible. The monotonic session start
 * remains unchanged, so foreground resume includes the time spent in the background. */
internal suspend fun collectVisibleSessionSeconds(
    visible: Flow<Boolean>,
    sessionStartElapsed: Long,
    elapsedRealtime: () -> Long,
    awaitTick: suspend () -> Unit = { delay(1000L) },
    onTick: (Long) -> Unit,
) {
    visible.distinctUntilChanged().collectLatest { shown ->
        if (shown) {
            while (true) {
                onTick(((elapsedRealtime() - sessionStartElapsed) / 1000L).coerceAtLeast(0L))
                awaitTick()
            }
        }
    }
}
