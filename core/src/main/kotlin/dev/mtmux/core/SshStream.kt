package dev.mtmux.core

import com.jcraft.jsch.ChannelDirectTCPIP
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

class SshStream internal constructor(
    private val channel: ChannelDirectTCPIP,
    private val release: () -> Unit
) : Closeable {
    val input = channel.inputStream
    val output = channel.outputStream
    private val closed = AtomicBoolean()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                channel.disconnect()
            } finally {
                release()
            }
        }
    }
}
