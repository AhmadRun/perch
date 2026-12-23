// The phone part of Temp Mail. The plugin's own helper talks to mail.tm outside the box;
// this script only gets its answers and draws them. It never sees the password or the token.
var input = JSON.parse(std.in.readAsString())
function read(t) { try { return JSON.parse(t) } catch (e) { return null } }
function two(en, ar) { return { en: en, ar: ar } }

if (input.action) {
  var m = read(input.result) || {}
  print(JSON.stringify(m.error ? { error: String(m.error) } : input.action === "read" ? { page: { title: m.subject || m.from || "", note: m.fromName ? m.fromName + " <" + m.from + ">" : m.from, text: m.text || "" } } : {}))
} else {
  var status = read(input.out.status) || {}, list = read(input.out.messages), card = { kind: "panel", title: "Temp Mail" }
  if (!status.address) {
    card.text = two("Make an address for sign-ups, so you don't give your real one.", "أنشئ عنوانًا للتسجيل في المواقع بدل عنوانك الحقيقي.")
    card.buttons = [{ name: two("New, 10 minutes", "جديد، 10 دقائق"), action: "new", value: "10", main: true }, { name: two("New, 30 minutes", "جديد، 30 دقيقة"), action: "new", value: "30" }]
  } else {
    card.big = status.address; card.copy = true; card.until = status.expiresAt * 1000
    card.buttons = [
      { name: two("+10 min", "+10 دقائق"), action: "extend" },
      { name: two("New", "جديد"), action: "new", value: "10", sure: two("The old address and its mail are deleted.", "سيُحذف العنوان القديم ورسائله.") },
      { name: two("Delete", "حذف"), action: "delete", sure: two("The address and its mail are deleted.", "سيُحذف العنوان ورسائله.") }
    ]
    if (Array.isArray(list)) {
      card.text = list.length ? two("Inbox", "الوارد") : two("No mail yet", "لا توجد رسائل بعد")
      card.rows = list.map(function(m) { return { title: m.fromName || m.from, text: m.subject || m.intro, at: Date.parse(m.createdAt), bold: !m.seen, action: "read", value: m.id } })
    } else card.text = list && list.error ? String(list.error) : two("Can't read the inbox now", "تعذرت قراءة الوارد الآن")
  }
  print(JSON.stringify(card))
}
