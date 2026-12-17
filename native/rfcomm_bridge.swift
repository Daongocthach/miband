import Foundation
import IOBluetooth

func logErr(_ message: String) {
    if let data = (message + "\n").data(using: .utf8) {
        FileHandle.standardError.write(data)
    }
}

final class RFCOMMDelegate: NSObject, IOBluetoothRFCOMMChannelDelegate {
    func rfcommChannelData(
        _ rfcommChannel: IOBluetoothRFCOMMChannel!,
        data dataPointer: UnsafeMutableRawPointer!,
        length dataLength: Int
    ) {
        guard dataLength > 0, let ptr = dataPointer else { return }
        let data = Data(bytes: ptr, count: dataLength)
        FileHandle.standardOutput.write(data)
    }

    func rfcommChannelClosed(_ rfcommChannel: IOBluetoothRFCOMMChannel!) {
        logErr("CLOSED")
        exit(0)
    }
}

let args = CommandLine.arguments
guard args.count >= 2 else {
    logErr("ERROR: Usage: rfcomm_bridge <MAC> [channel=5]")
    exit(2)
}

let mac = args[1]
let channelID: BluetoothRFCOMMChannelID = args.count >= 3 ? (UInt8(args[2]) ?? 5) : 5

guard let device = IOBluetoothDevice(addressString: mac) else {
    logErr("ERROR: Invalid Bluetooth MAC address: \(mac)")
    exit(2)
}

let delegate = RFCOMMDelegate()
var rfcommChannel: IOBluetoothRFCOMMChannel?

let openStatus = device.openRFCOMMChannelSync(
    &rfcommChannel,
    withChannelID: channelID,
    delegate: delegate
)

guard openStatus == kIOReturnSuccess, let channel = rfcommChannel else {
    logErr("ERROR: Failed to open RFCOMM channel \(channelID) to \(mac) (IOReturn=\(openStatus))")
    exit(1)
}

logErr("READY")

// Background reader: forwards raw bytes from stdin to the RFCOMM channel
DispatchQueue.global(qos: .userInitiated).async {
    let stdinHandle = FileHandle.standardInput
    let mtu = max(Int(channel.getMTU()), 256)
    while true {
        let chunk = stdinHandle.availableData
        if chunk.isEmpty {
            channel.close()
            exit(0)
        }
        var offset = 0
        while offset < chunk.count {
            let end = min(offset + mtu, chunk.count)
            var slice = [UInt8](chunk[offset..<end])
            let status = slice.withUnsafeMutableBytes { buf -> IOReturn in
                guard let base = buf.baseAddress else { return kIOReturnBadArgument }
                return channel.writeSync(base, length: UInt16(buf.count))
            }
            if status != kIOReturnSuccess {
                logErr("ERROR: RFCOMM write failed (IOReturn=\(status))")
                channel.close()
                exit(1)
            }
            offset = end
        }
    }
}

RunLoop.main.run()
