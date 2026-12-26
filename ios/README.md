# PDF Folio for iPhone and iPad

Swift and SwiftUI on top of PDFKit, for iOS 17 and newer. It follows the Android app, in a plainer iOS style.

- Build: `brew install xcodegen && xcodegen`, then open `PDFFolio.xcodeproj` in Xcode.
- Every push that touches `ios/` builds an unsigned IPA on GitHub (workflow **iOS**, artifact `ipa`) and runs the tests in a simulator.
- The Gemini key is not in the repository. `tools/package-ipa.py` adds it to an IPA; without it, people can enter their own key in Settings.

An unsigned IPA has to be signed when it is installed, for example with Sideloadly or AltStore and a free Apple ID
(the app then works for 7 days before it needs to be installed again), or with a paid Apple Developer account.
