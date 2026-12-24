package com.syncplay.android.net

/**
 * Messages waiting to go to one peer, in two queues: file-share data waits behind
 * everything else, so play, pause and chat never sit behind a transfer.
 *
 * Not thread-safe. [HostServer] guards every call with its own lock.
 *
 * @param maxShareBytes share data beyond this backlog is dropped
 * @param maxControlBytes a peer this far behind on ordinary messages is not coming back
 */
class PeerOutbox(
    private val maxShareBytes: Long,
    private val maxControlBytes: Long = 4L * 1024 * 1024,
) {
    class Item(val bytes: ByteArray, val isShare: Boolean)

    private val control = ArrayDeque<Item>()
    private val share = ArrayDeque<Item>()
    private var controlBytes = 0L

    /** Share data not yet written, including the message being written now. */
    var shareBytes = 0L
        private set

    /** @return false if the peer is hopelessly behind and should be disconnected */
    fun addControl(bytes: ByteArray): Boolean {
        if (controlBytes + bytes.size > maxControlBytes) return false
        control.addLast(Item(bytes, isShare = false))
        controlBytes += bytes.size
        return true
    }

    /** Drops [bytes] if the peer is too far behind; its transfer then fails at that gap. */
    fun addShare(bytes: ByteArray) {
        if (shareBytes > maxShareBytes) return
        share.addLast(Item(bytes, isShare = true))
        shareBytes += bytes.size
    }

    fun next(): Item? = control.removeFirstOrNull() ?: share.removeFirstOrNull()

    /** Call once [item] has been written, so its bytes stop counting as backlog. */
    fun written(item: Item) {
        if (item.isShare) shareBytes -= item.bytes.size else controlBytes -= item.bytes.size
    }
}
