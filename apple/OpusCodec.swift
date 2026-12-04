import Foundation
import AudioToolbox

extension Data {
    /// Drops `count` leading bytes and compacts slice storage once `startIndex` advances past 16 KB
    /// (or immediately when emptied). Swift's `Foundation.Data.removeFirst` only advances `startIndex`
    /// — even when `isEmpty` becomes true or `removeAll(keepingCapacity: true)` is called — which
    /// otherwise causes long-lived audio/socket stream buffers to grow `__DataStorage` into multi-GB swap.
    mutating func consumePrefix(_ count: Int) {
        if count >= self.count {
            self = Data()
            return
        }
        removeFirst(count)
        if startIndex >= 16_384 {
            self = Data(self)
        }
    }
}

/// Native AudioToolbox 48 kHz stereo Opus packetizer (Mac) and decoder (iOS / Mac tests).
/// Uses 20 ms (960-frame) CELT/Opus packets (~104 kbps stereo = ~13 KB/s) wrapped in BSA2 (0x32415342).
enum OpusWire {
    static let magic: UInt32 = 0x32415342 // "BSA2" little-endian
    static let sampleRate: UInt32 = 48_000
    static let framesPerPacket: Int = 960 // 20 ms at 48 kHz
    static let bytesPerPcmFrame: Int = 4  // Stereo 16-bit signed LE
    static let pcmChunkBytes: Int = framesPerPacket * bytesPerPcmFrame // 3840 bytes
}

private struct OpusEncodeInputContext {
    var supplied: Bool
    var pcmBase: UnsafeMutableRawPointer
    var frameCount: UInt32
}

private struct OpusDecodeInputContext {
    var supplied: Bool
    var opusBase: UnsafeMutableRawPointer
    var byteCount: UInt32
    var packetDesc: UnsafeMutablePointer<AudioStreamPacketDescription>
}

private let opusNeedMoreDataStatus: OSStatus = -19_482

final class OpusEncoder48k {
    private var converter: AudioConverterRef?
    private var pcmAccumulator = Data()
    private var sequence: UInt32 = 0

    init?(perChannelBitrate: UInt32 = 56_000) {
        var inDesc = AudioStreamBasicDescription(
            mSampleRate: Double(OpusWire.sampleRate),
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
            mBytesPerPacket: 4,
            mFramesPerPacket: 1,
            mBytesPerFrame: 4,
            mChannelsPerFrame: 2,
            mBitsPerChannel: 16,
            mReserved: 0
        )
        var outDesc = AudioStreamBasicDescription(
            mSampleRate: Double(OpusWire.sampleRate),
            mFormatID: kAudioFormatOpus,
            mFormatFlags: 0,
            mBytesPerPacket: 0,
            mFramesPerPacket: UInt32(OpusWire.framesPerPacket),
            mBytesPerFrame: 0,
            mChannelsPerFrame: 2,
            mBitsPerChannel: 0,
            mReserved: 0
        )
        var ref: AudioConverterRef?
        guard AudioConverterNew(&inDesc, &outDesc, &ref) == noErr, let enc = ref else {
            return nil
        }
        var bitrate = perChannelBitrate
        _ = AudioConverterSetProperty(enc, kAudioConverterEncodeBitRate, UInt32(MemoryLayout<UInt32>.size), &bitrate)
        self.converter = enc
        pcmAccumulator.reserveCapacity(OpusWire.pcmChunkBytes * 2)
    }

    deinit {
        if let converter { AudioConverterDispose(converter) }
    }

    func reset() {
        pcmAccumulator = Data()
        pcmAccumulator.reserveCapacity(OpusWire.pcmChunkBytes * 2)
        if let converter { AudioConverterReset(converter) }
    }

    /// Consumes a BSA1 (0x31415342) 48 kHz PCM packet and returns zero or more BSA2 (0x32415342) Opus frames.
    func pushPcmPacket(_ packet: Data) -> [Data] {
        guard let converter, packet.count > 24 else { return [] }
        let header: (magic: UInt32, rate: UInt32, frames: UInt32, capturedAt: UInt64) = packet.withUnsafeBytes { raw in
            (UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: 0, as: UInt32.self)),
             UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: 8, as: UInt32.self)),
             UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: 12, as: UInt32.self)),
             UInt64(littleEndian: raw.loadUnaligned(fromByteOffset: 16, as: UInt64.self)))
        }
        guard header.magic == 0x31415342,
              header.rate == OpusWire.sampleRate,
              header.frames > 0,
              packet.count == 24 + Int(header.frames) * OpusWire.bytesPerPcmFrame else {
            return []
        }

        // Compute the exact capture timestamp of pcmAccumulator[0] directly from CoreAudio's live
        // hostTime so Opus timestamps can never drift relative to PCM/video sync.
        let bufferedFrames = UInt64(pcmAccumulator.count / OpusWire.bytesPerPcmFrame)
        let bufferedNs = bufferedFrames * 1_000_000_000 / UInt64(OpusWire.sampleRate)
        var headCapturedAtNs = header.capturedAt >= bufferedNs ? (header.capturedAt - bufferedNs) : header.capturedAt
        pcmAccumulator.append(packet.subdata(in: 24..<packet.count))

        var outputFrames: [Data] = []
        let chunkNs = UInt64(OpusWire.framesPerPacket) * 1_000_000_000 / UInt64(OpusWire.sampleRate) // 20_000_000 ns
        while pcmAccumulator.count >= OpusWire.pcmChunkBytes {
            var chunk = Data(pcmAccumulator.prefix(OpusWire.pcmChunkBytes))
            pcmAccumulator.consumePrefix(OpusWire.pcmChunkBytes)
            let stamp = headCapturedAtNs
            headCapturedAtNs &+= chunkNs

            var encoded = [UInt8](repeating: 0, count: 1500)
            var pktDesc = AudioStreamPacketDescription()
            var ioPackets: UInt32 = 1

            let status: OSStatus = chunk.withUnsafeMutableBytes { pcmRaw in
                encoded.withUnsafeMutableBytes { encRaw in
                    guard let pcmPtr = pcmRaw.baseAddress, let encPtr = encRaw.baseAddress else { return -50 }
                    var ctx = OpusEncodeInputContext(supplied: false, pcmBase: pcmPtr, frameCount: UInt32(OpusWire.framesPerPacket))
                    let callback: AudioConverterComplexInputDataProc = { _, ioNumberDataPackets, ioData, _, userData in
                        let c = userData!.assumingMemoryBound(to: OpusEncodeInputContext.self)
                        if c.pointee.supplied {
                            ioNumberDataPackets.pointee = 0
                            return opusNeedMoreDataStatus
                        }
                        c.pointee.supplied = true
                        ioNumberDataPackets.pointee = c.pointee.frameCount
                        ioData.pointee.mNumberBuffers = 1
                        ioData.pointee.mBuffers.mNumberChannels = 2
                        ioData.pointee.mBuffers.mDataByteSize = c.pointee.frameCount * 4
                        ioData.pointee.mBuffers.mData = c.pointee.pcmBase
                        return noErr
                    }
                    var outList = AudioBufferList(
                        mNumberBuffers: 1,
                        mBuffers: AudioBuffer(mNumberChannels: 2, mDataByteSize: 1500, mData: encPtr)
                    )
                    return withUnsafeMutablePointer(to: &ctx) { ctxPtr in
                        AudioConverterFillComplexBuffer(converter, callback, ctxPtr, &ioPackets, &outList, &pktDesc)
                    }
                }
            }
            let byteLen = Int(pktDesc.mDataByteSize)
            guard (status == noErr || status == opusNeedMoreDataStatus), ioPackets == 1, byteLen > 0, byteLen <= 1400 else {
                continue
            }
            var frame = Data(count: 24 + byteLen)
            let seq = sequence
            sequence &+= 1
            frame.withUnsafeMutableBytes { raw in
                raw.storeBytes(of: OpusWire.magic.littleEndian, toByteOffset: 0, as: UInt32.self)
                raw.storeBytes(of: seq.littleEndian, toByteOffset: 4, as: UInt32.self)
                raw.storeBytes(of: OpusWire.sampleRate.littleEndian, toByteOffset: 8, as: UInt32.self)
                raw.storeBytes(of: UInt16(OpusWire.framesPerPacket).littleEndian, toByteOffset: 12, as: UInt16.self)
                raw.storeBytes(of: UInt16(byteLen).littleEndian, toByteOffset: 14, as: UInt16.self)
                raw.storeBytes(of: stamp.littleEndian, toByteOffset: 16, as: UInt64.self)
                if let dst = raw.baseAddress?.advanced(by: 24) {
                    _ = encoded.withUnsafeBytes { src in
                        memcpy(dst, src.baseAddress!, byteLen)
                    }
                }
            }
            outputFrames.append(frame)
        }
        return outputFrames
    }
}

final class OpusDecoder48k {
    private var converter: AudioConverterRef?

    init?() {
        var inDesc = AudioStreamBasicDescription(
            mSampleRate: Double(OpusWire.sampleRate),
            mFormatID: kAudioFormatOpus,
            mFormatFlags: 0,
            mBytesPerPacket: 0,
            mFramesPerPacket: UInt32(OpusWire.framesPerPacket),
            mBytesPerFrame: 0,
            mChannelsPerFrame: 2,
            mBitsPerChannel: 0,
            mReserved: 0
        )
        var outDesc = AudioStreamBasicDescription(
            mSampleRate: Double(OpusWire.sampleRate),
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
            mBytesPerPacket: 4,
            mFramesPerPacket: 1,
            mBytesPerFrame: 4,
            mChannelsPerFrame: 2,
            mBitsPerChannel: 16,
            mReserved: 0
        )
        var ref: AudioConverterRef?
        guard AudioConverterNew(&inDesc, &outDesc, &ref) == noErr, let dec = ref else {
            return nil
        }
        self.converter = dec
    }

    deinit {
        if let converter { AudioConverterDispose(converter) }
    }

    func reset() {
        if let converter { AudioConverterReset(converter) }
    }

    /// Decodes a raw RFC 6716 Opus payload into 16-bit signed LE stereo PCM.
    func decode(_ payload: Data, expectedFrames: Int = OpusWire.framesPerPacket) -> Data? {
        guard let converter, !payload.isEmpty, payload.count <= 1500 else { return nil }
        let maxFrames = max(expectedFrames, OpusWire.framesPerPacket)
        var decoded = Data(count: maxFrames * OpusWire.bytesPerPcmFrame)
        var outFrames = UInt32(maxFrames)
        let payloadBytes = UInt32(payload.count)
        var copy = payload
        let status: OSStatus = copy.withUnsafeMutableBytes { encRaw in
            decoded.withUnsafeMutableBytes { decRaw in
                guard let encPtr = encRaw.baseAddress, let decPtr = decRaw.baseAddress else { return -50 }
                var pktDesc = AudioStreamPacketDescription(
                    mStartOffset: 0,
                    mVariableFramesInPacket: UInt32(expectedFrames),
                    mDataByteSize: payloadBytes
                )
                let callback: AudioConverterComplexInputDataProc = { _, ioNumberDataPackets, ioData, outDataPacketDescription, userData in
                    let c = userData!.assumingMemoryBound(to: OpusDecodeInputContext.self)
                    if c.pointee.supplied {
                        ioNumberDataPackets.pointee = 0
                        return opusNeedMoreDataStatus
                    }
                    c.pointee.supplied = true
                    ioNumberDataPackets.pointee = 1
                    ioData.pointee.mNumberBuffers = 1
                    ioData.pointee.mBuffers.mNumberChannels = 2
                    ioData.pointee.mBuffers.mDataByteSize = c.pointee.byteCount
                    ioData.pointee.mBuffers.mData = c.pointee.opusBase
                    outDataPacketDescription?.pointee = c.pointee.packetDesc
                    return noErr
                }
                var outList = AudioBufferList(
                    mNumberBuffers: 1,
                    mBuffers: AudioBuffer(
                        mNumberChannels: 2,
                        mDataByteSize: UInt32(maxFrames * OpusWire.bytesPerPcmFrame),
                        mData: decPtr
                    )
                )
                return withUnsafeMutablePointer(to: &pktDesc) { pktPtr in
                    var ctx = OpusDecodeInputContext(
                        supplied: false,
                        opusBase: encPtr,
                        byteCount: payloadBytes,
                        packetDesc: pktPtr
                    )
                    return withUnsafeMutablePointer(to: &ctx) { ctxPtr in
                        AudioConverterFillComplexBuffer(converter, callback, ctxPtr, &outFrames, &outList, nil)
                    }
                }
            }
        }
        guard (status == noErr || status == opusNeedMoreDataStatus), outFrames > 0 else { return nil }
        let validBytes = Int(outFrames) * OpusWire.bytesPerPcmFrame
        if validBytes < decoded.count {
            decoded.removeSubrange(validBytes..<decoded.count)
        }
        return decoded
    }
}
