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
        ImGui::Text("Malachite DSP3: %s", self->statusText.load());
        const int error = self->lastError.load();
        if (error != 0) {
            ImGui::Text("Start error: %s (%d)", self->errorText(error), error);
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
        if (SmGui::Button("Inspect USB interfaces")) {
            self->diagnostics = backend::malachiteUsbDiagnostics();
        }
        ImGui::TextUnformatted("Native USBFS IQ: IF id 5 / alt 1 / EP 0x82, 192 kHz; CAT 19200 or 115200 baud.");
        if (!self->diagnostics.empty()) {
            ImGui::Separator();
            ImGui::TextWrapped("%s", self->diagnostics.c_str());
        }
    }

    static void start(void* ctx) {
        auto* self = static_cast<MalachiteDSP3SourceModule*>(ctx);
        if (self->running.exchange(true)) return;

        // USBFS IQ and CAT are opened by the worker, never on SDR++'s GUI thread.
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
        lastError.store(0);
        statusText.store("opening CAT");
        const int baud = baudIndex == 0 ? 19200 : 115200;
        int result = backend::malachiteCatOpen(baud);
        if (result != 0) {
            fail(1, result, "CAT open");
            backend::malachiteCatClose();
            return;
        }

        statusText.store("checking CAT ID");
        std::string radioId;
        if (!backend::malachiteCatGetId(radioId)) {
            fail(2, 0, "CAT ID query (no valid ID response)");
            backend::malachiteCatClose();
            return;
        }

        statusText.store("reading frequency");
        uint64_t radioFrequency = 0;
        if (!backend::malachiteCatGetFrequency(radioFrequency)) {
            fail(3, 0, "CAT frequency query (no valid FA response)");
            backend::malachiteCatClose();
            return;
        }

        statusText.store("opening USBFS IQ");
        result = backend::malachiteIqOpen(IQ_SAMPLE_RATE);
        if (result != 0) {
            fail(4, result, "USBFS isochronous IQ open");
            backend::malachiteCatClose();
            return;
        }

        frequency = static_cast<double>(radioFrequency);
        core::setInputSampleRate(IQ_SAMPLE_RATE, IQ_SAMPLE_RATE);
        statusText.store("receiving IQ 192 kHz");
        flog::info("Malachite DSP3 connected: {0}, {1} Hz, CAT {2} baud, IQ {3} samples/s",
                   radioId, radioFrequency, baud, IQ_SAMPLE_RATE);

        int16_t iq[IQ_READ_SHORTS];
        while (running.load()) {
            const int shortsRead = backend::malachiteIqRead(iq, IQ_READ_SHORTS);
            if (!running.load()) break;
            if (shortsRead < 0) {
                fail(5, shortsRead, "USBFS isochronous IQ read");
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
        if (lastError.load() == 0) statusText.store("stopped");
        stream.stopWriter();
    }

    void fail(int stage, int code, const char* operation) {
        lastError.store(code == 0 ? stage : code);
        statusText.store("failed");
        flog::error("Malachite DSP3: {0} failed (stage {1}, code {2})", operation, stage, code);
        running.store(false);
    }

    static const char* errorText(int code) {
        switch (code) {
            case 1: return "CAT open/USB permission";
            case 2: return "CAT ID response";
            case 3: return "CAT frequency response";
            case 4: return "IQ open";
            case 5: return "IQ read";
            case -5: return "CAT control interface busy";
            case -6: return "CAT data interface busy";
            case -7: return "CAT bulk endpoints missing";
            case -8: return "CAT line coding rejected";
            case -20: return "Malachite USB file descriptor unavailable";
            case -21: return "Could not duplicate USB file descriptor";
            case -22: return "USBFS could not claim IQ interface";
            case -23: return "Could not detach Android USB Audio driver";
            case -24: return "Could not claim IQ interface after driver detach";
            case -25: return "Could not select IQ alternate setting 1";
            case -26: return "USBFS URB allocation failed";
            case -27: return "USBFS isochronous transfer timeout";
            case -28: return "USBFS isochronous URB reap failed";
            case -29: return "No valid IQ isochronous packets received";
            default: return "see SDR++ log for USBFS/CAT error";
        }
    }
    std::string name;
    SourceManager::SourceHandler handler{};
    dsp::stream<dsp::complex_t> stream{"Malachite DSP3 IQ"};
    std::atomic<bool> running{false};
    std::atomic<const char*> statusText{"stopped"};
    std::atomic<int> lastError{0};
    std::thread workerThread;
    int baudIndex = 1;
    int refreshStatus = -1;
    std::string diagnostics;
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
