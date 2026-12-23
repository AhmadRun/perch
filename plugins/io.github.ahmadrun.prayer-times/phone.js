// The phone part of Prayer Times. It runs in Perch's box: no internet, no home folder.
// In: { settings, defaults, days } as JSON on stdin. Out: one card as JSON.
// The times come from the plugin's own PrayerTimes.js, so the phone and the bar always agree.
var source = std.loadFile("/plugin/PrayerTimes.js")
if (source === null) throw new Error("PrayerTimes.js is missing")
;(0, eval)(source.replace(/^\s*\.pragma.*$/m, ""))

function readJson(path) { try { return JSON.parse(std.loadFile(path)) || {} } catch (e) { return {} } }
var input = JSON.parse(std.in.readAsString())
function setting(k) { return input.settings[k] !== undefined ? input.settings[k] : input.defaults[k] }

// The same order as the bar widget: the chosen place, then the found one, then the weather place.
var store = readJson("/read/prayer-times.json"), weather = readJson("/read/weather.json")
var place = null, options = [store.mode === "manual" ? store.manual : null, store.auto, weather]
for (var i = 0; i < options.length && !place; i++) {
  var o = options[i]
  if (o && validCoordinates(o.latitude, o.longitude)) place = { name: String(o.name || ""), lat: parseFloat(o.latitude), lng: parseFloat(o.longitude) }
}

var arabic = { fajr: "الفجر", sunrise: "الشروق", dhuhr: "الظهر", asr: "العصر", maghrib: "المغرب", isha: "العشاء" }
var card = { kind: "times", title: { en: "Prayer Times", ar: "مواقيت الصلاة" }, note: place ? place.name : "", h12: setting("timeFormat") === "12h", remind: Number(setting("reminderMinutes")) || 0, items: [] }
if (place) {
  var now = new Date(), calc = { method: String(setting("method")), asr: String(setting("asrMethod")), offsetMinutes: Number(setting("offsetMinutes")) || 0 }
  for (var d = 0; d < input.days; d++) {
    schedule(new Date(now.getFullYear(), now.getMonth(), now.getDate() + d), place.lat, place.lng, calc).forEach(function(p) {
      var friday = p.key === "dhuhr" && p.time.getDay() === 5
      card.items.push({ name: { en: p.name, ar: friday ? "الجمعة" : arabic[p.key] }, at: p.time.getTime(), minor: !p.isPrayer, sound: p.key === "fajr" && setting("fajrAzanSound") ? "fajrAzanSound" : "azanSound" })
    })
  }
}
print(JSON.stringify(card))
