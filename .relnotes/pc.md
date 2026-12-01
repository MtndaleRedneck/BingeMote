## v1.11.0 - November 30, 2026

Everything between your phone and your PC is now encrypted.

**Added**
- Pairing: phones pair with a one-time 4-digit code, and the connection is locked to that phone
- All phone traffic to the PC is encrypted, including VLC controls and movies streamed from the phone
- VLC's remote control now only listens on this PC, and only the controls the phone needs are passed through

**Changed**
- Phones need to pair again once after updating
- The Windows firewall prompt text is simpler

**Fixed**
- Blocked requests that could have made VLC reach out to network shares and expose the PC's Windows login
