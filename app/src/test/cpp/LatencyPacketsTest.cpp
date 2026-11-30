#include <gtest/gtest.h>
#include <vector>
#include "LatencyFixture.h"
#include "core/CaptureConstants.h"
#include "core/LatencyPackets.h"
#include "core/LatencyProbe.h"

namespace {

using namespace dumble;
namespace lat = dumble::latency;

constexpr int kBitrate = latencytest::kTransmitBitrate;
constexpr int64_t kLead = kSampleRate / 5;   // 200 ms
// Opus's delay moves by up to two samples with the probe's place in a packet, as LatencyProbeTest
// allows.
constexpr double kPhaseError = 2;

// Quiet noise with the probe `lead` samples in and 200 ms after it, encoded and then numbered
// from `firstFrame`.
std::vector<lat::TimedPacket> spurt(int64_t lead, uint32_t seed, uint64_t firstFrame = 0) {
    const auto probe = lat::probe(lat::kProbePeak);
    auto pcm = latencytest::noise(lead + int64_t(probe.size()) + kSampleRate / 5, 20, seed);
    for (size_t i = 0; i < probe.size(); i++) pcm[lead + i] = int16_t(pcm[lead + i] + probe[i]);
    auto packets = lat::encode(pcm, kBitrate);
    for (auto& p : packets) p.frameNumber += firstFrame;
    return packets;
}

TEST(LatencyPackets, EncodeNumbersTwentyMillisecondPacketsFromZeroAndKeepsAPartialLast) {
    const auto packets = lat::encode(std::vector<int16_t>(kTxPacketSamples * 2 + 1, 0), kBitrate);
    ASSERT_EQ(packets.size(), 3u);
    EXPECT_EQ(packets[0].frameNumber, 0u);
    EXPECT_EQ(packets[1].frameNumber, 2u);
    EXPECT_EQ(packets[2].frameNumber, 4u);
}

TEST(LatencyPackets, LocateNamesWhereTheProbeSatInTheEncodedAudio) {
    // The frame numbers start far from 0.
    const auto d = lat::locate(spurt(kLead, 3, 7000), kBitrate);
    EXPECT_TRUE(d.found()) << d.peak << " over " << d.nextPeak;
    EXPECT_EQ(d.offset, kLead);

    const auto offBoundary = lat::locate(spurt(kLead + 333, 3, 7000), kBitrate);
    EXPECT_TRUE(offBoundary.found()) << offBoundary.peak << " over " << offBoundary.nextPeak;
    EXPECT_NEAR(double(offBoundary.offset), double(kLead + 333), kPhaseError);
}

TEST(LatencyPackets, AMissingPacketKeepsTheRestInPlace) {
    auto packets = spurt(kLead, 4);
    packets.erase(packets.begin() + 3);
    const auto d = lat::locate(packets, kBitrate);
    EXPECT_TRUE(d.found());
    EXPECT_NEAR(double(d.offset), double(kLead), kPhaseError);
}

TEST(LatencyPackets, APacketFarFromTheFirstIsSkipped) {
    auto packets = spurt(kLead, 5, 7000);
    packets.push_back({6000u, packets.front().opus});
    packets.push_back({7000u + 1'000'000u, packets.front().opus});
    const auto d = lat::locate(packets, kBitrate);
    EXPECT_TRUE(d.found());
    EXPECT_EQ(d.offset, kLead);
}

TEST(LatencyPackets, AMatchEarlierThanTheCodecDelayAllowsIsNotFound) {
    // The probe with its first 300 samples cut off still matches, 300 samples early.
    const auto probe = lat::probe(lat::kProbePeak);
    std::vector<int16_t> pcm(probe.begin() + 300, probe.end());
    pcm.resize(pcm.size() + kSampleRate / 5, 0);
    const auto d = lat::locate(lat::encode(pcm, kBitrate), kBitrate);
    EXPECT_GT(d.peak, 0.5f);
    EXPECT_FALSE(d.found());
}

TEST(LatencyPackets, ABitrateOpusRefusesFindsNothing) {
    EXPECT_TRUE(lat::encode(std::vector<int16_t>(kTxPacketSamples, 0), 0).empty());
    EXPECT_FALSE(lat::locate(spurt(kLead, 6), 0).found());
}

TEST(LatencyPackets, NoPacketsFindNothing) {
    EXPECT_FALSE(lat::locate({}, kBitrate).found());
}

}  // namespace
