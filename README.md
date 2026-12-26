# Blitz SDK for Android

Tells Blitz which creator an install, a sign-up or a purchase in your app came from, so the creator is paid for it.

Android 7 (API 24) and later. Kotlin or Java. No advertising ID, no fingerprinting.

## Add it

1. Add JitPack to the repositories in `settings.gradle.kts`, and the library to your app's `build.gradle.kts`:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.tryblitz:blitz-android-sdk:0.1.0")
}
```

2. In the Blitz dashboard, open **Settings → Connections → Blitz SDK → Android app**, add your app's package name and copy the app key.
3. Start the SDK when your app starts:

```kotlin
import app.tryblitz.sdk.Blitz

class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Blitz.configure(this, "blitz_app_…")
    }
}
```

4. Point your campaign's link at your app's page in Google Play: `https://play.google.com/store/apps/details?id=<your package name>`.

That is all an app needs for installs. For Google Play purchases, see "Purchases" below.

## What else you can tell it

```kotlin
Blitz.trackSignUp()                 // somebody made an account
Blitz.applyCode("MAYA20")           // somebody typed a creator's code
Blitz.handle(intent)                // a link opened the app; true if it was a creator's link
Blitz.track(purchase)               // a Purchase from your PurchasesUpdatedListener; only needed for things bought more than once
Blitz.setEnabled(false)             // stop reporting, if you ask your users first
```

From Java these are the same calls: `Blitz.configure(this, "blitz_app_…");`.

## How an install is matched

A tap on a creator's link goes straight to your app's page in Google Play, with the tap written into the address. Google Play keeps it through the install and hands it to your app (the Install Referrer). The first time your app is opened, the SDK asks Google Play for it and tells Blitz which tap the install came from.

- Nobody is shown anything, and nothing is copied or pasted.
- Google Play is asked once, on the first open. If it can't be reached, the SDK asks again on the next two opens, then stops.
- An install that didn't come through a creator's link is nobody's.
- To leave Google Play out of it, turn it off and hand over links yourself:

```kotlin
val options = Blitz.Options()
options.readsReferrer = false
Blitz.configure(this, "blitz_app_…", options)

Blitz.handle(intent)   // in the activity a link opens
```

## Purchases

Subscriptions and one-off unlocks bought through Google Play are picked up by themselves, whether you sell them with the Play Billing Library or through RevenueCat. The SDK uses the Billing Library your app already has (version 5 or later), only reads purchases, and never acknowledges or consumes one. Report coins, credits and anything else bought again and again with `Blitz.track(purchase)`, before your app consumes it.

Blitz asks Google what each purchase is, and for that it needs to be let in to your Play Console:

1. In Google Cloud, in any project of yours, switch on the **Google Play Android Developer API**, make a **service account**, and make a **JSON key** for it.
2. In Play Console, open **Users and permissions → Invite new users**, enter the service account's address, and give it **View financial data, orders, and cancellation survey responses** and **Manage orders and subscriptions** for your app.
3. In the Blitz dashboard, connect your Android app with that JSON key. Google can take up to a day to let a new account in.

Without the key, installs and sign-ups still count; purchases are answered with `unread` and earn nothing. Refunds need no code: Blitz asks Google for them a few times a day.

## What counts

Blitz doesn't take the app's word for anything, because the app key ships inside your app.

- An install or sign-up counts only with Google's signed word (Play Integrity) that this copy is the one Google Play distributes, got from Google Play, on a genuine phone. You set nothing up for this.
- A purchase counts only from what Google says about its purchase token.
- One phone is one install: deleting the app and installing it again doesn't count twice.
- Copies run from Android Studio, installed from a file, or bought by a licence tester are answered with `test` and earn nothing. Use them to check your set-up.

To see what the SDK does while you put it in (Logcat, tag `Blitz`):

```kotlin
val options = Blitz.Options()
options.logs = true
```

## What it sends

To `tryblitz.app`, and nowhere else:

- a random id this copy of your app made for itself (gone when the app is deleted)
- a value that is the same for your app on one phone, so a reinstall isn't counted twice: a hash of your package name and Android's per-app id (`ANDROID_ID`). It is not the advertising ID, and it differs from every other app's
- the creator's link or code the install came from, if any
- Google's signed word on this copy of your app, and the purchase tokens of Google Play purchases

It keeps a few values in a file in your app's own storage, which is left out of backups. It asks for one permission, `INTERNET`, and brings in Google's Install Referrer and Play Integrity libraries. What you declare in your Play Console **Data safety** form, and whether your app needs to ask before attributing installs, is for you to decide under your own listing and the laws you work under; `Blitz.setEnabled(false)` is there for when the answer is no.

## Licence

MIT.
