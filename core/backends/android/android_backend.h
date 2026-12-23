#pragma once
#include <vector>
#include <stdint.h>
#include <string>

namespace backend {
    struct DevVIDPID {
        uint16_t vid;
        uint16_t pid;
    };

    extern const std::vector<DevVIDPID> AIRSPY_VIDPIDS;
    extern const std::vector<DevVIDPID> AIRSPYHF_VIDPIDS;
    extern const std::vector<DevVIDPID> HACKRF_VIDPIDS;
    extern const std::vector<DevVIDPID> HYDRASDR_VIDPIDS;
    extern const std::vector<DevVIDPID> RTL_SDR_VIDPIDS;
    extern const std::vector<DevVIDPID> MALACHITE_VIDPIDS;

    int getDeviceFD(int& vid, int& pid, const std::vector<DevVIDPID>& allowedVidPids);

    // Malachite DSP3 CAT over its CDC-ACM USB interface.
    // Returns 0 when ready, 1 when Android permission is requested, -1 when absent.
    int malachiteUsbRefresh();
    std::string malachiteUsbDiagnostics();
    int malachiteCatOpen(int baudRate);
    int malachiteCatWrite(const uint8_t* data, int length);
    int malachiteCatRead(uint8_t* data, int capacity);
    void malachiteCatClose();
    bool malachiteCatGetId(std::string& id);
    bool malachiteCatGetFrequency(uint64_t& frequencyHz);
    bool malachiteCatSetFrequency(uint64_t frequencyHz);
    int malachiteIqOpen(int sampleRate);
    int malachiteIqRead(int16_t* interleavedIq, int maxShorts);
    void malachiteIqClose();

    std::string httpGet(const std::string& url);

    std::string getAudioSinkIds();
    std::string getAudioSourceIds();
    std::string scanAudioDevices();
    std::string startBtSco();
    std::string stopBtSco();

    void doPermissionsDialogs();
    std::string getBatteryLevel();

}