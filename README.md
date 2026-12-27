# LEDDMX-03 Remote

Android BLE remote for LEDDMX-03 controllers. Uses the confirmed FFE0/FFE1 service and characteristic, confirmed static RGB packet, and built-in effect packet IDs 135–157.

DIY, effect speed, and effect brightness are not enabled yet: the original app uses a separate 0x12 command family whose six parameters still need validation on the DMX-03 hardware. No guessed packets are sent.

APK is built by GitHub Actions on pushes to this repository.

Build workflow is configured in GitHub Actions.

Build retry after SDK package fix.
