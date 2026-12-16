#!/usr/bin/env python3
"""Print USB device info, then dump the USB-Serial/JTAG CDC output for N seconds."""
import os, sys, time
import espbridge as ub
import usb.core, usb.util

fd = os.environ.get("TERMUX_USB_FD")
if not fd:
    sys.exit("run via termux-usb")
secs = float(sys.argv[1]) if len(sys.argv) > 1 else 10.0
dev = ub.wrap_fd(int(fd))
print(dev.idVendor and hex(dev.idVendor), hex(dev.idProduct))
try:
    print("manufacturer", dev.manufacturer, "| product", dev.product)
except Exception as e:
    print("strings:", e)
cfg = dev.get_active_configuration()
print("config", cfg.bConfigurationValue, "interfaces", cfg.bNumInterfaces)
intf = None
for i in cfg:
    print(" if%d %02x/%02x/%02x" % (i.bInterfaceNumber, i.bInterfaceClass, i.bInterfaceSubClass, i.bInterfaceProtocol))
    if i.bInterfaceClass == 0x0A:
        intf = i
if intf is None:
    sys.exit("no CDC data interface -> app is NOT running as UAC")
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
if ep_in is None:
    sys.exit("no IN endpoint")
try:
    ub.reset_endpoint_toggles(dev, ep_in.bEndpointAddress, ep_in.bEndpointAddress & 0x0F)
except Exception as e:
    print("(toggles: %s)" % e)
print("listening %.0fs ..." % secs, flush=True)
end = time.time() + secs
buf = b""
while time.time() < end:
    try:
        data = ep_in.read(256, timeout=250)
        if len(data):
            buf += bytes(data)
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                print(line.decode("utf-8", "replace").rstrip("\r"))
    except usb.core.USBTimeoutError:
        pass
    except Exception as e:
        print("(read error: %s)" % e)
        break
if buf:
    print(buf.decode("utf-8", "replace"))
print("--- end of log ---")
