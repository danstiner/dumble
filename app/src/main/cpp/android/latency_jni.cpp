#include <jni.h>
#include <cstdint>
#include <vector>
#include "core/LatencyPackets.h"

#define FN(name) Java_me_danielstiner_dumble_mumble_voice_latency_NativeLatencyProbe_##name

namespace lat = dumble::latency;

extern "C" {

// NativeLatencyProbe bounds the lengths before it calls: a negative one would wrap to an enormous
// size for `pcm` here.
JNIEXPORT jobjectArray JNICALL
FN(encode)(JNIEnv* env, jobject, jint leadSamples, jboolean withProbe, jint tailSamples,
           jint bitrate) {
    std::vector<int16_t> pcm(size_t(leadSamples), 0);
    if (withProbe == JNI_TRUE) {
        const auto probe = lat::probe(lat::kProbePeak);
        pcm.insert(pcm.end(), probe.begin(), probe.end());
    }
    pcm.resize(pcm.size() + size_t(tailSamples), 0);
    const auto packets = lat::encode(pcm, bitrate);
    jobjectArray out = env->NewObjectArray(jsize(packets.size()), env->FindClass("[B"), nullptr);
    for (size_t i = 0; i < packets.size(); i++) {
        const auto& opus = packets[i].opus;
        jbyteArray bytes = env->NewByteArray(jsize(opus.size()));
        env->SetByteArrayRegion(bytes, 0, jsize(opus.size()),
                                reinterpret_cast<const jbyte*>(opus.data()));
        env->SetObjectArrayElement(out, jsize(i), bytes);
        env->DeleteLocalRef(bytes);
    }
    return out;
}

JNIEXPORT jint JNICALL FN(codecDelaySamples)(JNIEnv*, jobject, jint bitrate) {
    return jint(lat::codecDelay(bitrate));
}

// Three numbers as one array, because a JNI call returns a single value; NativeLatencyProbe's
// locateSamples names them. It builds `frames` and `packets` from one list, so they are the same
// length.
JNIEXPORT jdoubleArray JNICALL
FN(locateSamples)(JNIEnv* env, jobject, jlongArray frames, jobjectArray packets, jint bitrate) {
    const jsize n = env->GetArrayLength(frames);
    std::vector<jlong> frameNumbers(static_cast<size_t>(n));
    env->GetLongArrayRegion(frames, 0, n, frameNumbers.data());
    std::vector<lat::TimedPacket> timed(static_cast<size_t>(n));
    for (jsize i = 0; i < n; i++) {
        auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(packets, i));
        const jsize len = env->GetArrayLength(bytes);
        auto& packet = timed[size_t(i)];
        packet.frameNumber = uint64_t(frameNumbers[size_t(i)]);
        packet.opus.resize(size_t(len));
        env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte*>(packet.opus.data()));
        env->DeleteLocalRef(bytes);
    }
    const lat::Detection d = lat::locate(timed, bitrate);
    const jdouble result[3] = {d.found() ? jdouble(d.offset) : -1.0, d.peak, d.nextPeak};
    jdoubleArray out = env->NewDoubleArray(3);
    env->SetDoubleArrayRegion(out, 0, 3, result);
    return out;
}

}  // extern "C"
