package kr.hs.gwangyang.temidelivery

import kr.hs.gwangyang.temidelivery.aiguide.DeviceCommand
import kr.hs.gwangyang.temidelivery.aiguide.DeviceCommandAction

/** Small, testable boundary: no NLU, arbitrary SDK method names, or movement operations. */
class DeviceVolumeController(
    private val isReady: () -> Boolean,
    private val canChangeSettings: () -> Boolean,
    private val readVolume: () -> Int,
    private val writeVolume: (Int) -> Unit,
) {
    fun execute(command: DeviceCommand): Result<Int> = runCatching {
        check(isReady()) { "temi 연결이 준비된 뒤 다시 말씀해 주세요." }
        check(canChangeSettings()) { "음량을 조절하려면 앱에 temi SETTINGS 권한을 허용해 주세요." }
        val target = when (command.action) {
            DeviceCommandAction.VOLUME_SET -> requireNotNull(command.level).also { require(it in 0..10) }
            DeviceCommandAction.VOLUME_UP -> (currentVolume() + 1).coerceAtMost(10)
            DeviceCommandAction.VOLUME_DOWN -> (currentVolume() - 1).coerceAtLeast(0)
        }
        writeVolume(target)
        // SDK setVolume returns void and catches RemoteException; this is a request, not an acknowledgement.
        target
    }

    private fun currentVolume(): Int = readVolume().also {
        check(it in 0..10) { "현재 음량을 확인하지 못해 조절하지 않았습니다." }
    }
}
