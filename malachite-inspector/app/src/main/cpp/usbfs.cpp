#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <poll.h>
#include <unistd.h>
#include <cerrno>
#include <cstring>
#include <cstdlib>
#include <vector>
#include <string>
#include <sstream>
#include <algorithm>

extern "C" JNIEXPORT jstring JNICALL
Java_com_rc4fe_malachiteinspector_MainActivity_probeIsoNative(
    JNIEnv* env, jobject, jint fd, jint iface, jint alt, jint endpoint, jint packetSize) {
    std::ostringstream out;
    auto finish = [&]() { auto s=out.str(); return env->NewStringUTF(s.c_str()); };
    if(fd<0 || iface<0 || alt<0 || endpoint<0x80 || packetSize<=0 || packetSize>3072) {
        out<<"Invalid ISO parameters"; return finish();
    }
    int owned=dup(fd);
    if(owned<0) { out<<"dup failed errno="<<errno<<" "<<strerror(errno); return finish(); }
    unsigned int ifnum=static_cast<unsigned int>(iface);
    if(ioctl(owned,USBDEVFS_CLAIMINTERFACE,&ifnum)<0) {
        out<<"CLAIMINTERFACE IF="<<iface<<" failed errno="<<errno<<" "<<strerror(errno)
           <<". Android USB Audio driver may own the interface; not an IQ success.";
        close(owned); return finish();
    }
    usbdevfs_setinterface setting{};
    setting.interface=ifnum; setting.altsetting=static_cast<unsigned int>(alt);
    if(ioctl(owned,USBDEVFS_SETINTERFACE,&setting)<0) {
        out<<"SETINTERFACE alt="<<alt<<" failed errno="<<errno<<" "<<strerror(errno);
        ioctl(owned,USBDEVFS_RELEASEINTERFACE,&ifnum); close(owned); return finish();
    }
    constexpr int packets=8;
    auto* urb=static_cast<usbdevfs_urb*>(calloc(1,sizeof(usbdevfs_urb)+packets*sizeof(usbdevfs_iso_packet_desc)));
    std::vector<unsigned char> buffer(static_cast<size_t>(packets)*packetSize);
    if(!urb) { out<<"Allocation failed"; ioctl(owned,USBDEVFS_RELEASEINTERFACE,&ifnum); close(owned); return finish(); }
    urb->type=USBDEVFS_URB_TYPE_ISO; urb->endpoint=static_cast<unsigned char>(endpoint);
    urb->flags=USBDEVFS_URB_ISO_ASAP; urb->buffer=buffer.data();
    urb->buffer_length=static_cast<int>(buffer.size()); urb->number_of_packets=packets;
    for(int i=0;i<packets;i++) urb->iso_frame_desc[i].length=packetSize;
    if(ioctl(owned,USBDEVFS_SUBMITURB,urb)<0) {
        out<<"SUBMITURB failed errno="<<errno<<" "<<strerror(errno);
    } else {
        pollfd pfd{owned,POLLOUT,0};
        int ready;
        do { ready=poll(&pfd,1,2000); } while(ready<0 && errno==EINTR);
        if(ready<=0) {
            int pollError=errno;
            int discard=ioctl(owned,USBDEVFS_DISCARDURB,urb);
            out<<"ISO timeout/poll="<<ready<<" errno="<<pollError<<" discard="<<discard<<"; ";
        }
        void* completed=nullptr;
        int rc;
        do { rc=ioctl(owned,USBDEVFS_REAPURB,&completed); } while(rc<0 && errno==EINTR);
        if(rc<0) out<<"REAPURB failed errno="<<errno<<" "<<strerror(errno);
        else if(completed!=urb) out<<"Unexpected completed URB";
        else {
            int total=0, good=0;
            for(int i=0;i<packets;i++) {
                auto &p=urb->iso_frame_desc[i];
                out<<"packet "<<i<<" status="<<p.status<<" bytes="<<p.actual_length<<"; ";
                if(p.status==0 && p.actual_length>0) { total+=p.actual_length; good++; }
            }
            out<<"URB status="<<urb->status<<" packetsWithData="<<good<<" bytes="<<total;
            if(total>0) out<<" (transport data received; IQ format not verified)";
        }
    }
    setting.altsetting=0;
    ioctl(owned,USBDEVFS_SETINTERFACE,&setting);
    ioctl(owned,USBDEVFS_RELEASEINTERFACE,&ifnum);
    close(owned); free(urb); return finish();
}
