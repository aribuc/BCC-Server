# 📝 Open tasks

## Server
- [ ] Try the setup on real hardware, so far it only ran on virtual computers. Measure how much power the server uses while doing so
- [ ] Updates from GitHub: try the first update on the test server.
      Built and checked on a laptop, but it has never run on a complete server. It also brings the apps, once they are released
- [ ] Look at “Connect a device” on iPhone, Windows and Mac

## Before finished programs are handed out
- [ ] Offer the installation stick and the finished apps as a release, but only once the points below are done
- [ ] Android apps and MediaSorter: `apps.yml` builds them without the certificate and the address of the first server. Still missing: the key
  for signing and the first release, both with `platform/deploy/apps-release.sh`
- [ ] BCC-Sync and BCC VPN for Linux still have the certificate and the address of the first server built in. Until they are out of them, both
  are not offered on other servers
- [ ] Licences of the installation image: the source code of every Debian package next to it in the same release, a note “based on Debian 13,
  not affiliated with the Debian project” with THIRD_PARTY.md, every firmware licence checked one by one, the licence texts stay inside.
  Until then images only for tests, deleted after a few days
- [ ] Build and try the BCC app with “Connect the app” and the QR sign-in once from start to finish

## Apps
- [ ] Try Calendar 1.0.13 on a real phone (changing months)
- [ ] Try the calendar reminder on a real iPad
- [ ] Try the browser extension and the websites in Firefox, have the extension signed by Mozilla
- [ ] Gallerie: unblurring photos, postponed. NAFNet does it visibly well, but takes about 67 s per 12 MP photo on a mid-range phone (SM6225)
  with LiteRT, and the picture came out broken (NaN). It needs a faster model

## Ideas
- [ ] Own apps for iPhone and iPad. Needs a Mac and the Apple developer account
