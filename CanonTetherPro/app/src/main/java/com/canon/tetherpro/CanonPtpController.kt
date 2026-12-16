package com.canon.tetherpro

import android.hardware.usb.*
import android.util.Log
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CanonPtpController(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onPhotoReceived: (ByteArray) -> Unit
) {
    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var transactionId = 1
    private var pollingJob: Job? = null

    companion object {
        private const val TAG = "CanonPTP"
        private const val TYPE_COMMAND: Short = 1
        private const val TYPE_DATA: Short = 2
        private const val TYPE_RESPONSE: Short = 3

        private const val OP_OPEN_SESSION: Short = 0x1002
        private const val OP_GET_OBJECT: Short = 0x1009
        private const val OP_EOS_SET_REMOTE_MODE: Short = 0x9114.toShort()
        private const val OP_EOS_SET_EVENT_MODE: Short = 0x9115.toShort()
        private const val OP_EOS_GET_EVENT: Short = 0x9116.toShort()

        private const val EVENT_DIR_ITEM_CREATED = 0xC181
        private const val EVENT_REQUEST_TRANSFER = 0xC186
    }

    fun start(scope: CoroutineScope): Boolean {
        val intf = device.getInterface(0)
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
            }
        }
        if (epIn == null || epOut == null) return false

        connection = usbManager.openDevice(device) ?: return false
        connection?.claimInterface(intf, true)
        usbInterface = intf

        sendCommand(OP_OPEN_SESSION, intArrayOf(1))
        sendCommand(OP_EOS_SET_REMOTE_MODE, intArrayOf(1))
        sendCommand(OP_EOS_SET_EVENT_MODE, intArrayOf(1))

        pollingJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { pollCanonEvents() }
                delay(250)
            }
        }
        return true
    }

    private fun pollCanonEvents() {
        val eventData = sendCommand(OP_EOS_GET_EVENT) ?: return
        if (eventData.size < 8) return

        val buf = ByteBuffer.wrap(eventData).order(ByteOrder.LITTLE_ENDIAN)
        while (buf.remaining() >= 8) {
            val recordSize = buf.int
            val eventCode = buf.int
            if (recordSize <= 8 || recordSize - 8 > buf.remaining()) break

            if (eventCode == EVENT_DIR_ITEM_CREATED || eventCode == EVENT_REQUEST_TRANSFER) {
                val objectHandle = buf.int
                buf.position(buf.position() + (recordSize - 12))
                Log.d(TAG, "Ảnh mới từ Canon 600D! Handle: 0x${Integer.toHexString(objectHandle)}")

                val photoBytes = sendCommand(OP_GET_OBJECT, intArrayOf(objectHandle))
                if (photoBytes != null && photoBytes.size > 1024) {
                    onPhotoReceived(photoBytes)
                }
            } else {
                buf.position(buf.position() + (recordSize - 8))
            }
        }
    }

    private fun sendCommand(opCode: Short, params: IntArray = intArrayOf()): ByteArray? {
        val conn = connection ?: return null
        val outEp = epOut ?: return null
        val inEp = epIn ?: return null

        val tid = transactionId++
        val length = 12 + params.size * 4
        val cmdBuf = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(length)
            putShort(TYPE_COMMAND)
            putShort(opCode)
            putInt(tid)
            params.forEach { putInt(it) }
        }

        if (conn.bulkTransfer(outEp, cmdBuf.array(), length, 3000) < 0) return null
        return readResponseAndData(conn, inEp)
    }

    private fun readResponseAndData(conn: UsbDeviceConnection, inEp: UsbEndpoint): ByteArray? {
        val chunk = ByteArray(16384)
        var dataPayload: ByteArray? = null

        while (true) {
            val bytesRead = conn.bulkTransfer(inEp, chunk, chunk.size, 5000)
            if (bytesRead < 12) break

            val header = ByteBuffer.wrap(chunk, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
            val totalLength = header.int
            val containerType = header.short

            if (containerType == TYPE_DATA) {
                val output = ByteArrayOutputStream()
                output.write(chunk, 12, bytesRead - 12)
                var totalRead = bytesRead
                while (totalRead < totalLength) {
                    val more = conn.bulkTransfer(inEp, chunk, chunk.size, 5000)
                    if (more <= 0) break
                    output.write(chunk, 0, more)
                    totalRead += more
                }
                dataPayload = output.toByteArray()
            } else if (containerType == TYPE_RESPONSE) {
                break
            }
        }
        return dataPayload
    }

    fun stop() {
        pollingJob?.cancel()
        usbInterface?.let { connection?.releaseInterface(it) }
        connection?.close()
    }
}