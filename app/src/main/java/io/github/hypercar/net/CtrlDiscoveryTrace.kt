package io.github.hypercar.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Keep diagnostic I/O off the callers that hold connection or Bluetooth locks. */
internal class CtrlDiscoveryTrace(scope: CoroutineScope, log: (String) -> Unit) {
    private val pending = Channel<String>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init { scope.launch { for (line in pending) log(line) } }

    fun enqueue(line: String) { pending.trySend(line) }
}
