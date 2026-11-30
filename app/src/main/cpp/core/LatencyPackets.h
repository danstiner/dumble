#pragma once
#include <cstdint>
#include <vector>
#include "core/LatencyProbe.h"

// The probe as voice packets, and the search for it in voice packets: what the on-device latency
// check sends, and how it reads what its own capture produced.
namespace dumble::latency {

/** The level the check sends its probe at, about -26 dBFS. find()'s correlation is normalized,
 *  so the search depends on neither this level nor the level the probe is heard at. */
constexpr int16_t kProbePeak = 1640;

/** One Opus packet at its frame number, which counts 10 ms frames. */
struct TimedPacket {
    uint64_t frameNumber;
    std::vector<uint8_t> opus;
};

/** `pcm` through a new encoder at `bitrate` in 20 ms packets, as Dumble's capture encodes a
 *  spurt, with frame numbers from 0 in steps of two. A partial last packet is padded with
 *  silence. Empty when the encoder cannot be built or fails. */
std::vector<TimedPacket> encode(const std::vector<int16_t>& pcm, int bitrate);

/** How many samples later the probe comes out of Opus at `bitrate` than it went in, measured by
 *  encoding it and finding it again; -1 when it is not found. */
int64_t codecDelay(int bitrate);

/** Decodes `packets`, encoded at `bitrate` and given in frame order, onto one timeline that
 *  starts at the first packet's frame, and finds the probe in it. A missing frame is silence. A
 *  packet before the first, or more than 10 s after it, is skipped. `offset` counts samples from
 *  the timeline's start, less codecDelay(), so it names where the probe sat in the audio that was
 *  encoded. It is negative, and the probe not found, when the match sits earlier than that delay
 *  allows or the delay could not be measured. */
Detection locate(const std::vector<TimedPacket>& packets, int bitrate);

}  // namespace dumble::latency
