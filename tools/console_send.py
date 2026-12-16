#!/usr/bin/env python3
"""Send lines to the firmware console (USB-Serial/JTAG CDC) and print the reply."""
import os, sys, time
import espbridge as ub
import usb.core, usb.util

fd = os.environ.get("TERMUX_USB_FD")
if not fd:
    sys.exit("run via termux-usb")
lines = sys.argv[1:] or ["status"]
dev = ub.wrap_fd(int(fd))
cfg = dev.get_active_configuration()
intf = next((i for i in cfg if i.bInterfaceClass == 0x0A), None)
if intf is None:
    sys.exit("no CDC data interface")
try:
    if dev.is_kernel_driver_active(intf.bInterfaceNumber):
        dev.detach_kernel_driver(intf.bInterfaceNumber)
except Exception as e:
    print("(detach: %s)" % e)
try:
    ub.claim_device(dev, intf.bInterfaceNumber, fd_wrapped=True)
except Exception as e:
    print("(claim: %s)" % e)
ep_in = next((ep for ep in intf if ep.bEndpointAddress & usb.util.ENDPOINT_IN), None)
ep_out = next((ep for ep in intf if not (ep.bEndpointAddress & usb.util.ENDPOINT_IN)), None)
for ep in (ep_in, ep_out):
    try:
        ub.reset_endpoint_toggles(dev, ep.bEndpointAddress, ep.bEndpointAddress & 0x0F)
    except Exception as e:
        print("(toggles: %s)" % e)

def drain(secs):
    end = time.time() + secs
    buf = b""
    while time.time() < end:
        try:
            d = ep_in.read(256, timeout=200)
            if len(d):
                buf += bytes(d)
        except usb.core.USBTimeoutError:
            pass
        except Exception as e:
            print("(read err: %s)" % e); break
    return buf.decode("utf-8", "replace")

print(drain(0.4), end="")
for ln in lines:
    print(">>", ln)
    ep_out.write((ln + "\n").encode(), timeout=500)
    print(drain(1.5), end="")
print("\n--- done ---")
