#!/usr/bin/env python3
"""Print what the phone sees on the board's USB port (read-only, no writes).

Run through termux-usb, e.g.:
    termux-usb -r -E -e "python3 tools/usb_info.py" /dev/bus/usb/001/002

Uses espbridge (ships with nrflash), which wraps Android's USB fd into a
libusb handle with LIBUSB_OPTION_NO_DEVICE_DISCOVERY.
"""
import os
import sys

import espbridge as ub

CLASSES = {0x01: "audio", 0x02: "CDC control", 0x03: "HID", 0x08: "mass storage",
           0x0A: "CDC data", 0x0E: "video", 0xEF: "misc / IAD", 0xFF: "vendor specific"}


def main():
    fd = os.environ.get("TERMUX_USB_FD") or (sys.argv[1] if len(sys.argv) > 1 else None)
    if fd is None:
        sys.exit("no fd: run me via termux-usb -r -E -e ...")

    try:
        dev = ub.wrap_fd(int(fd))
    except Exception as e:  # noqa: BLE001
        sys.exit(f"cannot open USB device: {e}")

    vid, pid = dev.idVendor, dev.idProduct
    print(f"VID:PID   {vid:04X}:{pid:04X}  {ub.describe_device(dev)}")
    for field in ("manufacturer", "product", "serial_number"):
        try:
            print(f"{field:<9} {getattr(dev, field)!r}")
        except Exception as e:  # noqa: BLE001
            print(f"{field:<9} (unreadable: {e})")

    audio = False
    for cfg in dev:
        print(f"config    {cfg.bConfigurationValue}: {cfg.bNumInterfaces} interfaces")
        for intf in cfg:
            cls = CLASSES.get(intf.bInterfaceClass, f"0x{intf.bInterfaceClass:02X}")
            if intf.bInterfaceClass == 0x01:
                audio = True
            eps = " ".join(f"ep{ep.bEndpointAddress:02X}" for ep in intf)
            print(f"  if{intf.bInterfaceNumber}  {intf.bInterfaceClass:02X}/{intf.bInterfaceSubClass:02X}"
                  f"  {cls:<15} {eps}")

    print()
    if audio:
        print("-> Audio class interface present: the mic firmware is running.")
    elif vid == 0x303A and pid == 0x1001:
        print("-> Only USB-Serial/JTAG: the app is NOT running (download mode, or crash-looping).")
    else:
        print("-> No audio interface seen.")


if __name__ == "__main__":
    main()
