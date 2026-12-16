#!/usr/bin/env python3
"""Dump the ESP32-S3 boot log over its USB-Serial-JTAG CDC port (read-only).

usage (via termux-usb, same as usb_info):
    termux-usb -r -E -e "python3 tools/serial_log.py" /dev/bus/usb/001/002

Reads the CDC data IN endpoint for a few seconds and prints what the ROM /
firmware sends. No writes, no resets.
"""
import os
import sys
import time

import espbridge as ub
import usb.core
import usb.util


def main():
    secs = float(sys.argv[1]) if len(sys.argv) > 1 else 6.0
    fd = os.environ.get("TERMUX_USB_FD")
    if not fd:
        sys.exit("run via: termux-usb -r -E -e 'python3 tools/serial_log.py' <dev>")

    dev = ub.wrap_fd(int(fd))
    cfg = dev.get_active_configuration()
    intf = None
    for i in cfg:
        if i.bInterfaceClass == 0x0A:  # CDC data
            intf = i
            break
    if intf is None:
        sys.exit("no CDC data interface (device is not the USB-Serial/JTAG unit)")

    # Android's kernel driver (cdc_acm) is normally bound to this interface:
    # detach it first, otherwise libusb_claim_interface returns EBUSY.
    try:
        if dev.is_kernel_driver_active(intf.bInterfaceNumber):
            dev.detach_kernel_driver(intf.bInterfaceNumber)
    except Exception as e:  # noqa: BLE001
        print(f"(detach: {e})")
    try:
        ub.claim_device(dev, intf.bInterfaceNumber, fd_wrapped=True)
    except Exception as e:  # noqa: BLE001
        print(f"(claim: {e})")
    ep_in = None
    for ep in intf:
        if ep.bEndpointAddress & usb.util.ENDPOINT_IN:
            ep_in = ep
    if ep_in is None:
        sys.exit("no IN endpoint")
    ub.reset_endpoint_toggles(dev, ep_in.bEndpointAddress,
                              ep_in.bEndpointAddress & 0x0F)
    print(f"listening {secs:.0f}s on if{intf.bInterfaceNumber} ep{ep_in.bEndpointAddress:02X} ...",
          flush=True)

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
        except Exception as e:  # noqa: BLE001
            print(f"(read error: {e})")
            break
    if buf:
        print(buf.decode("utf-8", "replace"))
    print("--- end of log ---")


if __name__ == "__main__":
    main()
