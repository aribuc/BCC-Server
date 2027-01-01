# Server-Code

Every BCC server has its own certificate authority. So that an app knows it is talking to the right server, it asks for the **Server-Code**
the first time you sign in to a new server, for example `Y0HF-PZ1V-WJ9V-XVYB`.

- How it is made: the first 80 bits of SHA-256 over the root certificate (DER), as 16 characters from `0123456789ABCDEFGHJKMNPQRSTVWXYZ`, in groups of four.
  Only the characters count: dashes, spaces and lower case don't matter.
- It is not a secret. It reveals nothing about the data, it only proves which server is answering.
- **QR code:** The administration shows address and code together as a QR code with the text `bccserver:<address>/<Server-Code>`, for example
  `bccserver:192.168.1.20/Y0HF-PZ1V-WJ9V-XVYB`. Whoever scans it when signing in does not have to type either of them. The app compares the code
  with the certificate in the same way. Gallerie (since 1.0.43, `data/ServerCode.kt`), Calendar (since 1.0.13), Store (since 1.0.6)
  and the BCC app can do this (`NewServer.kt`, the same file in all three).
- It is on the emergency sheet and in the administration under “Einstellungen” → “Geräte verbinden” (settings → connect devices).
- It stays the same, even after restoring from a backup, because the certificate is part of the backup.

In the code: `server_code()` in `deploy/setup/machine.py` and `server/bcc/routes_admin.py` (both have to give the same result, see `server/tests/test_server_code.py`).
