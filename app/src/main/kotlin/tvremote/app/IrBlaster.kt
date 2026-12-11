package tvremote.app

import android.content.Context
import android.hardware.ConsumerIrManager
import tvremote.core.SharpIr

/**
 * The phone's infrared emitter, if it has one (detected automatically). Used as a backup
 * when the TV can't be reached over Wi-Fi, e.g. to switch it on from deep standby.
 */
class IrBlaster(context: Context) {
    private val manager = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

    val available: Boolean = runCatching {
        val m = manager ?: return@runCatching false
        m.hasIrEmitter() && m.carrierFrequencies.let { ranges ->
            ranges.isNullOrEmpty() || ranges.any { SharpIr.CARRIER_HZ in it.minFrequency..it.maxFrequency }
        }
    }.getOrDefault(false)

    /** Sends [keyCode] by infrared. False if there is no emitter or no IR code for that key. */
    fun send(keyCode: Int): Boolean {
        if (!available) return false
        val pattern = SharpIr.patternFor(keyCode) ?: return false
        return runCatching { manager!!.transmit(SharpIr.CARRIER_HZ, pattern) }.isSuccess
    }

    fun hasCode(keyCode: Int) = available && SharpIr.patternFor(keyCode) != null
}
