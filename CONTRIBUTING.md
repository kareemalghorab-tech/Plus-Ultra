# Contributing

Open an issue with a reproducible example before making a large behavioral change. Use synthetic data. Do not attach private reports, package inventories, credentials, signing files or device identifiers.

1. Keep changes focused. Describe the affected mode and how users can reverse any settings change.
2. Keep English and Arabic text in sync. Preserve formatter arguments, test RTL and consider accessibility at large font sizes.
3. Keep the production sources in build.sh and pure Java dependencies in test.sh current.
4. Add regression coverage and run both languages. Distinguish JVM checks from device tests in the pull request.
5. Preserve package identity, numeric mode IDs and backup compatibility. Explain any migration and test it on disposable data.

Avoid new broad permissions and background polling unless the benefit and cost can be measured. Do not commit compiled APKs or keystores.
