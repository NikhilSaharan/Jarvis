# GEMINI.md — J.A.R.V.I.S. Engineering Rules

Follow [AGENTS.md](./AGENTS.md) strictly on every task:

1. Code likhne se pehle related files poori padho.
2. Har behaviour change ke saath unit test likho; bug fix ka test pehle fail hona chahiye.
3. Kaam ke baad `scripts/verify.bat` (Windows) ya `scripts/verify.sh` (Linux/macOS) ZAROOR chalao.
4. Final reply mein command aur uska actual output (passed/failed count) paste karo.
5. Fail ho to fix karo. Test delete, `@Ignore` ya assertion kamzor karna mana hai.
6. Command chal na sake to saaf bolo "tests run nahi hue" aur wajah batao.
7. Ek baar mein sirf ek phase. Phase ke bahar ka code mat badlo.
8. Kabhi bhi real API keys, tokens ya signing passwords Git repo ya public APK mein commit/hardcode mat karo.
9. Har phase / deployable change complete hone par `android/app/build.gradle.kts` aur `version.json` dono mein `versionCode` (+1), `versionName`, aur `changelog` ZAROOR bump karo taaki push + CI build ke baad phone par app automatically OTA update ho jaaye.
