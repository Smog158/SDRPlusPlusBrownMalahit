#include <utils/flog.h>
#include <module.h>
#include <gui/gui.h>
#include <gui/smgui.h>
#include <signal_path/signal_path.h>
#include <core.h>
#include <dsp/types.h>
#include <android_backend.h>

#include <atomic>
#include <algorithm>
#include <cstdint>
#include <thread>
#include <string>
#include <utility>

SDRPP_MOD_INFO{
    /* Name:            */ "malachite_dsp3_source",
    /* Description:     */ "Malahit/Malachite DSP3 USB CAT and IQ source",
    /* Author:          */ "RC4FE + ChatGPT",
    /* Version:         */ 1, 0, 0,
    /* Max instances    */ 1
};

class MalachiteDSP3SourceModule : public ModuleManager::Instance {
public:
    explicit MalachiteDSP3SourceModule(std::string instanceName) : name(std::move(instanceName)) {
        handler.ctx = this;
        handler.selectHandler = menuSelected;
        handler.deselectHandler = menuDeselected;
        handler.menuHandler = menuHandler;
        handler.startHandler = start;
        handler.stopHandler = stop;
        handler.tuneHandler = tune;
        handler.stream = &stream;
        sigpath::sourceManager.registerSource("Malachite DSP3", &handler);
    }

    ~MalachiteDSP3SourceModule() override {
        stop(this);
        sigpath::sourceManager.unregisterSource("Malachite DSP3");
    }

    void postInit() override {}
    void enable() override { enabled = true; }
    void disable() override { enabled = false; }
    bool isEnabled() override { return enabled; }

private:
    static constexpr int IQ_SAMPLE_RATE = 192000;
    static constexpr int IQ_READ_SHORTS = 8192;

    static void menuSelected(void* ctx) {
        auto* self = static_cast<MalachiteDSP3SourceModule*>(ctx);
        core::setInputSampleRate(IQ_SAMPLE_RATE, IQ_SAMPLE_RATE);
        flog::info("Malachite DSP3 source selected");
    }

    static void menuDeselected(void*) {}

    static void menuHandler(void* ctx) {
        auto* self = static_cast<MalachiteDSP3SourceModule*>(ctx);
        if (self->running.load()) {
            ImGui::TextUnformatted("Malachite DSP3: receiving IQ at 192 kHz");
        } else {
            ImGui::TextUnformatted("Malachite DSP3: stopped");
        }

        SmGui::LeftLabel("CAT baud rate");
        SmGui::FillWidth();
        const char* baudItems = "19200\0""115200\0";
        if (!self->running.load()) {
            SmGui::Combo("##_malachite_cat_baud", &self->baudIndex, baudItems);
        } else {
            SmGui::BeginDisabled();
            SmGui::Combo("##_malachite_cat_baud", &self->baudIndex, baudItems);
            SmGui::EndDisabled();
        }
        if (SmGui::Button("Refresh USB")) {
            self->refreshStatus = backend::malachiteUsbRefresh();
        }
        switch (self->refreshStatus) {
            case 0: ImGui::TextUnformatted("USB: Malachite DSP3 detected and permission ready"); break;
            case 1: ImGui::TextUnformatted("USB: permission request sent; approve Android dialog"); break;
            case -1: ImGui::TextUnformatted("USB: Malachite DSP3 not found"); break;
            default: ImGui::TextUnformatted("USB: refresh failed; reconnect receiver and retry"); break;
        }
        ImGui::TextUnformatted("IQ format: USB Audio, stereo PCM16, 192000 samples/s");
    }

    static void start(void* ctx) {
        auto* self = static_cast<MalachiteDSP3SourceModule*>(ctx);
        if (self->running.exchange(true)) return;

        // Never open USB/CAT or AudioRecord on SDR++'s GUI thread.
        if (self->workerThread.joinable()) {
            self->stream.stopWriter();
            backend::malachiteIqClose();
            self->workerThread.join();
            self->stream.clearWriteStop();
            backend::malachiteCatClose();
        }
        self->stream.clearWriteStop();
        self->workerThread = std::thread(&MalachiteDSP3SourceModule::worker, self);
    }

    static void stop(void* ctx) {
        auto* self = static_cast<MalachiteDSP3SourceModule*>(ctx);
        const bool wasRunning = self->running.exchange(false);

        // Cleanup must also run when the worker has already stopped after an
        // input error; otherwise its std::thread remains joinable and the
        // next start or module destruction can terminate the process.
        self->stream.stopWriter();
        backend::malachiteIqClose();
        if (self->workerThread.joinable()) self->workerThread.join();
        self->stream.clearWriteStop();
        backend::malachiteCatClose();
        if (wasRunning) flog::info("Malachite DSP3 stopped");
    }

    static void tune(double freq, void* ctx) {
        auto* self = static_cast<MalachiteDSP3SourceModule*>(ctx);
        if (!(freq > 0.0) || freq > 99999999999.0) return;
        self->frequency = freq;
        if (!self->running.load()) return;

        const auto hz = static_cast<uint64_t>(freq + 0.5);
        if (!backend::malachiteCatSetFrequency(hz)) {
            flog::error("Malachite DSP3: CAT tune failed at {0} Hz", hz);
        }
    }

    void worker() {
        const int baud = baudIndex == 0 ? 19200 : 115200;
        int result = backend::malachiteCatOpen(baud);
        if (result != 0) {
            flog::error("Malachite DSP3: CAT open failed ({0})", result);
            running.store(false);
            backend::malachiteCatClose();
            return;
        }

        std::string radioId;
        if (!backend::malachiteCatGetId(radioId)) {
            flog::error("Malachite DSP3: CAT ID query failed; check USB permission and baud rate");
            running.store(false);
            backend::malachiteCatClose();
            return;
        }

        uint64_t radioFrequency = 0;
        if (!backend::malachiteCatGetFrequency(radioFrequency)) {
            flog::error("Malachite DSP3: CAT frequency query failed");
            running.store(false);
            backend::malachiteCatClose();
            return;
        }

        result = backend::malachiteIqOpen(IQ_SAMPLE_RATE);
        if (result != 0) {
            flog::error("Malachite DSP3: IQ input open failed ({0}); verify USB Audio profile", result);
            running.store(false);
            backend::malachiteCatClose();
            return;
        }

        frequency = static_cast<double>(radioFrequency);
        core::setInputSampleRate(IQ_SAMPLE_RATE, IQ_SAMPLE_RATE);
        flog::info("Malachite DSP3 connected: {0}, {1} Hz, CAT {2} baud, IQ {3} samples/s",
                   radioId, radioFrequency, baud, IQ_SAMPLE_RATE);

        int16_t iq[IQ_READ_SHORTS];
        while (running.load()) {
            const int shortsRead = backend::malachiteIqRead(iq, IQ_READ_SHORTS);
            if (!running.load()) break;
            if (shortsRead < 0) {
                flog::error("Malachite DSP3: IQ USB audio read failed ({0})", shortsRead);
                break;
            }
            if (shortsRead == 0) continue;

            const int samples = shortsRead / 2;
            for (int i = 0; i < samples; i++) {
                stream.writeBuf[i].re = static_cast<float>(iq[2 * i]) / 32768.0f;
                stream.writeBuf[i].im = static_cast<float>(iq[2 * i + 1]) / 32768.0f;
            }
            if (!stream.swap(samples)) break;
        }
        running.store(false);
        // Wake the DSP consumer if the USB audio endpoint fails or disconnects.
        stream.stopWriter();
    }

    std::string name;
    SourceManager::SourceHandler handler{};
    dsp::stream<dsp::complex_t> stream{"Malachite DSP3 IQ"};
    std::atomic<bool> running{false};
    std::thread workerThread;
    int baudIndex = 1;
    int refreshStatus = -1;
    double frequency = 127263000.0;
    bool enabled = true;
};

MOD_EXPORT void _INIT_() {}

MOD_EXPORT ModuleManager::Instance* _CREATE_INSTANCE_(std::string name) {
    return new MalachiteDSP3SourceModule(std::move(name));
}

MOD_EXPORT void _DELETE_INSTANCE_(ModuleManager::Instance* instance) {
    delete static_cast<MalachiteDSP3SourceModule*>(instance);
}

MOD_EXPORT void _END_() {}
