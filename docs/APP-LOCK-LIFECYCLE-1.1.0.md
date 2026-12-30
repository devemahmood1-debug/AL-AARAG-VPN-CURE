# App-lock lifecycle verification

- The app asks for Android device credentials at a fresh launch when App Lock is enabled.
- After the app has entered its main UI, leaving it in the background starts a 30-second relock timer.
- Returning before 30 seconds does not interrupt system file pickers, VPN consent, or other short system flows.
- Returning after 30 seconds requires device credential confirmation.
- Cancelling the confirmation closes the Activity without displaying profile content.
- Successful unlock restores the tunnel state listener, handshake monitor, shield animation, and foreground network callback.
- The app never reads, stores, or exports the device PIN, password, or biometric data.
