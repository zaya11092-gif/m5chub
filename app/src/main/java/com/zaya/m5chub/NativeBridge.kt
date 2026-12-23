package com.zaya.m5chub

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Called from the Python backend (via Chaquopy) when printer events happen.
 * Python side: from com.zaya.m5chub import NativeBridge; NativeBridge.onLayerChange(...)
 */
object NativeBridge {

    data class PrintEvent(val started: Boolean, val ok: Boolean, val filename: String)
    data class LayerEvent(val current: Int, val total: Int)

    private val _printEvents = MutableSharedFlow<PrintEvent>(extraBufferCapacity = 16)
    private val _layerEvents = MutableSharedFlow<LayerEvent>(extraBufferCapacity = 256)
    private val _backendReady = MutableStateFlow(false)

    val printEvents: SharedFlow<PrintEvent> = _printEvents
    val layerEvents: SharedFlow<LayerEvent> = _layerEvents
    val backendReady: StateFlow<Boolean> = _backendReady

    @JvmStatic
    fun onPrintStart(filename: String?) {
        _printEvents.tryEmit(PrintEvent(true, true, filename ?: "unknown"))
    }

    @JvmStatic
    fun onPrintEnd(ok: Boolean) {
        _printEvents.tryEmit(PrintEvent(false, ok, ""))
    }

    @JvmStatic
    fun onLayerChange(current: Int, total: Int) {
        _layerEvents.tryEmit(LayerEvent(current, total))
    }

    @JvmStatic
    fun markReady() {
        _backendReady.value = true
    }
}
