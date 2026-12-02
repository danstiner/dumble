#include "core/LatencyPackets.h"

#include <algorithm>
#include "core/AudioDecoder.h"
#include "core/AudioEncoder.h"
#include "core/CaptureConstants.h"

namespace dumble::latency {

namespace {

// 10 s, past any probe's slice of capture. The frame numbers size the timeline, and a stray
// one would ask for an allocation whose failure ends the app through JNI, or for a search that
// takes seconds.
constexpr uint64_t kMaxSpanFrames = 1000;

// The probe's place in `packets` as decoded, the codec's delay still in it.
Detection search(const std::vector<TimedPacket>& packets) {
    if (packets.empty()) return {-1, 0, 0};
    auto decoder = playout::AudioDecoder::create(kSampleRate, kChannels);
    if (!decoder) return {-1, 0, 0};
    const uint64_t first = packets.front().frameNumber;
    std::vector<int16_t> timeline;
    int16_t frame[kTxPacketSamples];
    for (const auto& p : packets) {
        // Unsigned: a packet before the first wraps to far after it.
        const uint64_t after = p.frameNumber - first;
        if (after > kMaxSpanFrames) {
            continue;
        }
        const int n = decoder->decode(p.opus.data(), int(p.opus.size()), frame, kTxPacketSamples);
        if (n <= 0) {
            continue;
        }
        const size_t start = size_t(after) * kFrameSamples;
        if (timeline.size() < start + size_t(n)) timeline.resize(start + size_t(n), 0);
        std::copy_n(frame, n, timeline.begin() + start);
    }
    return find(timeline.data(), int64_t(timeline.size()), probe(kProbePeak));
}

}  // namespace

std::vector<TimedPacket> encode(const std::vector<int16_t>& pcm, int bitrate) {
    auto encoder = AudioEncoder::create(kSampleRate, kChannels, bitrate);
    if (!encoder) return {};
    std::vector<TimedPacket> out;
    int16_t frame[kTxPacketSamples];
    uint8_t bytes[kMaxPacketBytes];
    for (size_t at = 0; at < pcm.size(); at += kTxPacketSamples) {
        const size_t n = std::min(pcm.size() - at, size_t(kTxPacketSamples));
        std::fill(std::copy_n(pcm.begin() + at, n, frame), frame + kTxPacketSamples, int16_t(0));
        const int len = encoder->encode(frame, kTxPacketSamples, bytes, sizeof bytes);
        if (len <= 0) return {};
        out.push_back({out.size() * kFramesPerPacket, {bytes, bytes + len}});
    }
    return out;
}

int64_t codecDelay(int bitrate) {
    const auto p = probe(kProbePeak);
    // Four packets of silence either side: find() needs audio beyond the probe to compare its
    // match against.
    const int64_t at = 4 * kTxPacketSamples;
    std::vector<int16_t> pcm(size_t(at) + p.size() + size_t(at), 0);
    std::copy(p.begin(), p.end(), pcm.begin() + at);
    const Detection d = search(encode(pcm, bitrate));
    return d.found() ? d.offset - at : -1;
}

Detection locate(const std::vector<TimedPacket>& packets, int bitrate) {
    Detection d = search(packets);
    const int64_t delay = codecDelay(bitrate);
    d.offset = delay >= 0 ? d.offset - delay : -1;
    return d;
}

}  // namespace dumble::latency
