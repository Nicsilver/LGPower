cat <<'EOF' > app/src/main/java/com/nic/lgpower/IrAppliancesActivity.kt
package com.nic.lgpower

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class IrAppliancesActivity : AppCompatActivity() {

    private lateinit var transmitter: IrTransmitter
    private var selected = ApplianceType.AIRTEL_STB
    private val acStates = mutableMapOf(
        ApplianceType.HITACHI_AC to AcState(powerOn = false, tempC = 24),
        ApplianceType.LG_AC to AcState(powerOn = false, tempC = 24)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ir_appliances)

        transmitter = IrTransmitter(this)
        val tvStatus = findViewById<TextView>(R.id.tvIrStatus)
        val tvSelected = findViewById<TextView>(R.id.tvSelectedAppliance)

        tvStatus.text = if (transmitter.isAvailable()) {
            "IR blaster ready (38 kHz)"
        } else {
            "No IR emitter detected on this device"
        }

        fun selectAppliance(type: ApplianceType, label: String) {
            selected = type
            tvSelected.text = "Active: $label"
        }

        findViewById<Button>(R.id.btnOpenLgTv).setOnClickListener {
            selectAppliance(ApplianceType.LG_TV, "LG TV")
        }
        findViewById<Button>(R.id.btnOpenAirtel).setOnClickListener {
            selectAppliance(ApplianceType.AIRTEL_STB, "Airtel STB")
        }
        findViewById<Button>(R.id.btnOpenHitachiAc).setOnClickListener {
            selectAppliance(ApplianceType.HITACHI_AC, "Hitachi A/C")
        }
        findViewById<Button>(R.id.btnOpenLgAc).setOnClickListener {
            selectAppliance(ApplianceType.LG_AC, "LG A/C")
        }

        findViewById<Button>(R.id.btnPowerOn).setOnClickListener { sendPower(true, tvStatus) }
        findViewById<Button>(R.id.btnPowerOff).setOnClickListener { sendPower(false, tvStatus) }
        findViewById<Button>(R.id.btnTempOrChUp).setOnClickListener { adjustPrimary(1, tvStatus) }
        findViewById<Button>(R.id.btnTempOrChDown).setOnClickListener { adjustPrimary(-1, tvStatus) }
        findViewById<Button>(R.id.btnModeOrOk).setOnClickListener { sendModeOrOk(tvStatus) }
        findViewById<Button>(R.id.btnFanOrMute).setOnClickListener { sendFanOrMute(tvStatus) }
    }

    private fun sendPower(on: Boolean, statusView: TextView) {
        val res = when (selected) {
            ApplianceType.LG_TV -> transmitter.transmit(IrAppliancesCodes.CARRIER_38KHZ, IrAppliancesCodes.lgTvPowerToggle)
            ApplianceType.AIRTEL_STB -> transmitter.transmit(IrAppliancesCodes.CARRIER_38KHZ, IrAppliancesCodes.airtelPowerToggle)
            ApplianceType.HITACHI_AC, ApplianceType.LG_AC -> {
                val next = (acStates[selected] ?: AcState()).copy(powerOn = on)
                acStates[selected] = next
                val (hz, pattern) = IrAppliancesCodes.buildAcPattern(selected, next)
                transmitter.transmit(hz, pattern)
            }
        }
        statusView.text = res.fold(
            onSuccess = { "Sent ${selected.name} power ${if (on) "ON" else "OFF"}" },
            onFailure = { "IR error: ${it.message}" }
        )
    }

    private fun adjustPrimary(delta: Int, statusView: TextView) {
        val res = when (selected) {
            ApplianceType.AIRTEL_STB -> {
                val pattern = if (delta > 0) IrAppliancesCodes.airtelChUp else IrAppliancesCodes.airtelChDown
                transmitter.transmit(IrAppliancesCodes.CARRIER_38KHZ, pattern)
            }
            ApplianceType.HITACHI_AC, ApplianceType.LG_AC -> {
                val cur = acStates[selected] ?: AcState()
                val next = cur.copy(powerOn = true, tempC = (cur.tempC + delta).coerceIn(16, 30))
                acStates[selected] = next
                val (hz, pattern) = IrAppliancesCodes.buildAcPattern(selected, next)
                transmitter.transmit(hz, pattern)
            }
            ApplianceType.LG_TV -> transmitter.transmit(IrAppliancesCodes.CARRIER_38KHZ, IrAppliancesCodes.lgTvPowerToggle)
        }
        statusView.text = res.fold(
            onSuccess = { "Updated ${selected.name}" },
            onFailure = { "IR error: ${it.message}" }
        )
    }

    private fun sendModeOrOk(statusView: TextView) {
        val res = when (selected) {
            ApplianceType.HITACHI_AC, ApplianceType.LG_AC -> {
                val cur = acStates[selected] ?: AcState()
                val next = cur.copy(powerOn = true, mode = (cur.mode + 1) % 4)
                acStates[selected] = next
                val (hz, pattern) = IrAppliancesCodes.buildAcPattern(selected, next)
                transmitter.transmit(hz, pattern)
            }
            else -> transmitter.transmit(IrAppliancesCodes.CARRIER_38KHZ, IrAppliancesCodes.airtelOk)
        }
        statusView.text = res.fold(
            onSuccess = { "Sent mode/OK to ${selected.name}" },
            onFailure = { "IR error: ${it.message}" }
        )
    }

    private fun sendFanOrMute(statusView: TextView) {
        val res = when (selected) {
            ApplianceType.HITACHI_AC, ApplianceType.LG_AC -> {
                val cur = acStates[selected] ?: AcState()
                val next = cur.copy(powerOn = true, fan = (cur.fan + 1) % 4)
                acStates[selected] = next
                val (hz, pattern) = IrAppliancesCodes.buildAcPattern(selected, next)
                transmitter.transmit(hz, pattern)
            }
            else -> transmitter.transmit(IrAppliancesCodes.CARRIER_38KHZ, IrAppliancesCodes.airtelMute)
        }
        statusView.text = res.fold(
            onSuccess = { "Sent fan/mute to ${selected.name}" },
            onFailure = { "IR error: ${it.message}" }
        )
    }
}
EOF
