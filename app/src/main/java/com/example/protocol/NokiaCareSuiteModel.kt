// Copyright (c) 2018, Rene Lergner - @Heathcliff74xda
//
// Permission is hereby granted, free of charge, to any person obtaining a
// copy of this software and associated documentation files (the "Software"),
// to deal in the Software without restriction, including without limitation
// the rights to use, copy, modify, merge, publish, distribute, sublicense,
// and/or sell copies of the Software, and to permit persons to whom the
// Software is furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
// FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
// DEALINGS IN THE SOFTWARE.

package com.example.protocol

import com.example.usb.AndroidUsbConnection
import com.example.util.AppLogger
import java.nio.charset.StandardCharsets

/**
 * Ported from `Models/Lumia/NCSd/NokiaCareSuiteModel.cs`: `WPinternals.Models.Lumia.NCSd.NokiaCareSuiteModel`
 */
class NokiaCareSuiteModel(
    val usbConnection: AndroidUsbConnection
) : AutoCloseable {

    private var messageId: Int = 0

    /**
     * Original C#: `NokiaCareSuiteModel.ExecuteJsonMethodAsync(string JsonMethod, Dictionary<string, object> Params)`
     * in `Models/Lumia/NCSd/NokiaCareSuiteModel.cs`.
     *
     * Serializes the JSON-RPC 2.0 request as ASCII bytes, logs the exact hex bytes sent,
     * writes to `Device.OutputPipe` (bulk OUT pipe of the Normal/Label interface), and does NOT wait for a reply.
     */
    fun executeJsonMethodAsync(jsonMethod: String, params: Map<String, Any>?) {
        synchronized(usbConnection.usbLock) {
            val id = messageId++
            val request = buildJsonRpcRequest(id, jsonMethod, params)
            val outBuffer = request.toByteArray(StandardCharsets.US_ASCII)

            val ifaceInfo = "IF#${usbConnection.claimedInterface.id}" +
                "(alt=${usbConnection.claimedInterface.alternateSetting}, " +
                "OUT=0x${"%02X".format(usbConnection.outputEndpoint.address)}" +
                (usbConnection.matchedGuidLabel?.let { ", $it" } ?: "") + ")"
            val fullHex = HexConverter.convertHexToString(outBuffer, " ", maxBytes = outBuffer.size)
            try {
                usbConnection.writePipe(outBuffer, 0, outBuffer.size)
                AppLogger.logHexExchange(
                    label = "NCSd JSON-RPC ($jsonMethod) on $ifaceInfo",
                    txHex = fullHex,
                    rxHex = "<async write: no reply awaited (ASCII: $request)>",
                    status = "SENT (${outBuffer.size}B)"
                )
            } catch (ex: Exception) {
                AppLogger.logHexExchange(
                    label = "NCSd JSON-RPC ($jsonMethod) on $ifaceInfo",
                    txHex = fullHex,
                    rxHex = "<write error: ${ex.message}>",
                    status = "ERR"
                )
                throw ex
            }
        }
    }

    /**
     * Original C#: `NokiaCareSuiteModel.ExecuteJsonMethodAsJsonToken(string JsonMethod, Dictionary<string, object> Params, string ResultElement)`
     * in `Models/Lumia/NCSd/NokiaCareSuiteModel.cs`.
     */
    fun executeJsonMethod(jsonMethod: String, params: Map<String, Any>?): String? {
        val buffer = ByteArray(0x10000)
        val length: Int
        synchronized(usbConnection.usbLock) {
            val id = messageId++
            val request = buildJsonRpcRequest(id, jsonMethod, params)
            val outBuffer = request.toByteArray(StandardCharsets.US_ASCII)
            val fullHex = HexConverter.convertHexToString(outBuffer, " ", maxBytes = outBuffer.size)

            usbConnection.writePipe(outBuffer, 0, outBuffer.size)
            length = usbConnection.readPipe(buffer, 0, buffer.size)
            val rxBytes = buffer.copyOf(length.coerceAtLeast(0))
            val rxHex = HexConverter.convertHexToString(rxBytes, " ", maxBytes = 64)
            AppLogger.logHexExchange(
                label = "NCSd JSON-RPC ($jsonMethod)",
                txHex = fullHex,
                rxHex = rxHex,
                status = "OK (${length}B)"
            )
        }
        return if (length > 0) String(buffer, 0, length, StandardCharsets.US_ASCII) else null
    }

    /**
     * Original C#: `SwitchModeViewModel.StartSwitch()` (case `PhoneInterfaces.Lumia_Normal` / `Lumia_Label` -> `TargetMode = PhoneInterfaces.Lumia_Flash`)
     * in `ViewModels/SwitchModeViewModel.cs` lines 291-334.
     *
     * Sends:
     * `{"jsonrpc":"2.0","id":0,"method":"SetDeviceMode","params":{"DeviceMode":"Flash","ResetMethod":"HwReset","MessageVersion":0}}`
     */
    fun rebootToFlashMode() {
        val params = linkedMapOf<String, Any>(
            "DeviceMode" to "Flash",
            "ResetMethod" to "HwReset"
        )
        executeJsonMethodAsync("SetDeviceMode", params)
    }

    override fun close() {
        usbConnection.close()
    }

    companion object {
        /**
         * Builds the exact JSON string produced by `JsonSerializer.Serialize(new { jsonrpc, id, method, @params })`
         * in `NokiaCareSuiteModel.ExecuteJsonMethodAsync`.
         */
        fun buildJsonRpcRequest(id: Int, jsonMethod: String, params: Map<String, Any>?): String {
            val paramsBuilder = StringBuilder()
            paramsBuilder.append("{")
            var first = true
            if (params != null) {
                for ((key, value) in params) {
                    if (!first) paramsBuilder.append(",")
                    first = false
                    paramsBuilder.append("\"").append(escapeJson(key)).append("\":")
                    when (value) {
                        is ByteArray -> {
                            paramsBuilder.append("[")
                            value.forEachIndexed { idx, b ->
                                if (idx > 0) paramsBuilder.append(",")
                                paramsBuilder.append(b.toInt() and 0xFF)
                            }
                            paramsBuilder.append("]")
                        }
                        is Number, is Boolean -> paramsBuilder.append(value.toString())
                        else -> paramsBuilder.append("\"").append(escapeJson(value.toString())).append("\"")
                    }
                }
            }
            if (!first) paramsBuilder.append(",")
            paramsBuilder.append("\"MessageVersion\":0")
            paramsBuilder.append("}")

            return "{\"jsonrpc\":\"2.0\",\"id\":$id,\"method\":\"${escapeJson(jsonMethod)}\",\"params\":$paramsBuilder}"
        }

        private fun escapeJson(value: String): String {
            return value.replace("\\", "\\\\").replace("\"", "\\\"")
        }
    }
}
