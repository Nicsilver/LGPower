package com.nic.lgpower

import android.content.Context
import android.hardware.ConsumerIrManager
import android.os.Build

enum class ApplianceType {
    LG_TV,
    AIRTEL_STB,
    HITACHI_AC,
    LG_AC
}

data class AcState(
    val powerOn: Boolean = false,
    val tempC: Int = 24,
    val mode: Int = 1,
    val fan: Int = 1,
    val swing: Boolean = false
)

object IrAppliancesCodes {
    const val CARRIER_38KHZ = 38_000

    val lgTvPowerToggle = intArrayOf(9000, 4500, 560, 1690, 560, 560)
    val airtelPowerToggle = intArrayOf(9000, 4500, 560, 560, 560, 1690)
    val airtelChUp = intArrayOf(9000, 4500, 560, 1690, 560, 1690)
    val airtelChDown = intArrayOf(9000, 4500, 560, 560, 560, 560)
    val airtelOk = intArrayOf(9000, 4500, 1690, 560, 560, 560)
    val airtelMute = intArrayOf(9000, 4500, 560, 1690, 560, 560)

    fun buildAcPattern(type: ApplianceType, state: AcState): Pair<Int, IntArray> {
        val header = if (type == ApplianceType.HITACHI_AC) {
            intArrayOf(3400, 1700)
        } else {
            intArrayOf(8500, 4200)
        }
        val clampedTemp = state.tempC.coerceIn(16, 30)
        val payloadBits = buildList {
            add(if (state.powerOn) 1 else 0)
            add((state.mode ushr 1) and 1)
            add(state.mode and 1)
            val tempOffset = clampedTemp - 16
            for (bit in 3 downTo 0) add((tempOffset ushr bit) and 1)
            add((state.fan ushr 1) and 1)
            add(state.fan and 1)
            add(if (state.swing) 1 else 0)
            add(if (type == ApplianceType.HITACHI_AC) 1 else 0)
        }
        val pulses = ArrayList<Int>(header.size + payloadBits.size * 2 + 2)
        pulses.addAll(header.toList())
        for (bit in payloadBits) {
            pulses.add(420)
            pulses.add(if (bit == 1) 1250 else 420)
        }
        pulses.add(420)
        pulses.add(40_000)
        return CARRIER_38KHZ to pulses.toIntArray()
    }
}

class IrTransmitter(context: Context) {
    private val irManager: ConsumerIrManager? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        } else {
            null
        }

    fun isAvailable(): Boolean = irManager?.hasIrEmitter() == true

    fun transmit(carrierHz: Int, patternUs: IntArray): Result<Unit> {
        val manager = irManager ?: return Result.failure(IllegalStateException("No IR service"))
        if (!manager.hasIrEmitter()) {
            return Result.failure(IllegalStateException("Device has no IR emitter"))
        }
        return runCatching {
            manager.transmit(carrierHz, patternUs)
        }
    }
}
