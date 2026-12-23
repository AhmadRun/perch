import QtQuick
import Quickshell
import Quickshell.Io
import qs.Commons
import qs.Commons as Commons
import qs.Ui

BarWidget {
  id: root
  moduleName: "io.github.ahmadrun.perch"
  implicitWidth: button.implicitWidth
  implicitHeight: button.implicitHeight

  readonly property string program: Quickshell.env("HOME") + "/.local/bin/perch"
  property bool live: true            // false while looking at the plugin with test data
  property bool service: false
  readonly property string version: "1.2.1"
  property bool missing: false        // the laptop program is not installed yet
  readonly property bool outdated: service && json !== "" && phone.version !== version
  function setup() {
    close()
    var here = decodeURIComponent(String(Qt.resolvedUrl("../install.sh")).replace("file://", ""))
    Quickshell.execDetached(["omarchy-launch-floating-terminal-with-presentation", "bash '" + here.replace(/'/g, "'\\''") + "'"])
  }

  // The features of the phone, shown as a grid of folders. The cursor moves with the arrow keys.
  readonly property var features: ["send", "screen", "messages", "hotspot", "ring", "link"]
  readonly property var icons: ({ send: "󰁝", screen: "󰄜", messages: "󰍪", hotspot: "󰀃", ring: "󰂜", link: "󰌹" })
  property string cursor: "send"
  function has(f) {
    if (phone.connected !== true) return false
    return f === "send" ? !busy && ask === null : f === "screen" ? phone.via === "wifi" : f === "messages" ? phone.calls === true : f === "link" ? phone.link === true : true
  }
  function on(f) { return f === "screen" ? !!phone.show : f === "ring" ? phone.ringing === true : false }
  function hint(f) {
    if (f === "screen" && phone.show) return strings.t(phone.show.open ? "screen.close" : "screen.opening")
    if (f === "ring" && phone.ringing) return strings.t("ring.stop")
    return strings.t(f === "send" ? "send" : f)
  }
  function act(f) {
    if (!has(f)) return
    cursor = f
    if (f === "send") { close(); send("send") }
    else if (f === "screen") { var open = !!phone.show; send(open ? "screen-stop" : "screen"); if (!open) close() }
    else if (f === "messages") openMessages()
    else if (f === "hotspot") { close(); send("hotspot") }
    else if (f === "ring") send(phone.ringing ? "ring-stop" : "ring")
    else send("phone-link")
  }
  function move(by) {
    var l = features.filter(has); if (l.length === 0) return
    var i = l.indexOf(cursor)
    cursor = i < 0 ? l[0] : l[Math.max(0, Math.min(l.length - 1, i + by))]
  }
  // "Nothing phone (1)" becomes "nothing-phone-1", like a folder name.
  function folder(name) { return String(name || "").toLowerCase().replace(/[\s()\/]+/g, "-").replace(/^-+|-+$/g, "") || "phone" }
  property bool popupOpen: false
  property bool removing: false
  property string json: ""            // the last line from `perch watch`
  readonly property var phone: read(json)
  readonly property var pairing: phone.pairing || null
  readonly property bool low: phone.connected === true && !phone.charging && typeof phone.battery === "number" && phone.battery <= 15

  function read(line) {
    try { var v = JSON.parse(line); return v && typeof v === "object" ? v : {} } catch (e) { return {} }
  }
  function sendAnswer() {
    if (answer.text.trim() === "" || talk.running) return
    replyFailed = false
    request({ cmd: "reply", id: replying, text: answer.text })
  }
  function close() { popupOpen = false; removing = false; replying = ""; allNotes = false; closeMessages() }
  function send(name, value) { Quickshell.execDetached(value === undefined ? [program, name] : [program, name, String(value)]) }
  function sendFiles(urls) {
    var paths = []
    for (var i = 0; i < urls.length; i++) {
      var u = String(urls[i])
      if (u.indexOf("file:///") === 0) paths.push(decodeURIComponent(u.slice(7)))
    }
    if (paths.length > 0) Quickshell.execDetached([program, "send"].concat(paths))
  }
  function size(n) {
    if (typeof n !== "number") return ""
    if (n < 1e6) return Commons.I18n.formatNumber(Math.ceil(n / 1000)) + " KB"
    return n < 1e9 ? Commons.I18n.formatNumber(n / 1e6, 1) + " MB" : Commons.I18n.formatNumber(n / 1e9, 1) + " GB"
  }
  readonly property var call: phone.call || null
  property bool messages: false       // the Messages view is open
  readonly property var thread_: phone.sms_open || null
  function openMessages() { messages = true; message.text = ""; send("sms-list") }
  function closeMessages() { if (messages) { messages = false; send("sms-close") } }
  function sendMessage() {
    if (message.text.trim() === "" || talk.running || !thread_) return
    request({ cmd: "sms", id: thread_.id, text: message.text })
    sent = message.text
  }
  property string sent: ""
  readonly property var smsResult: phone.sms_sent
  onSmsResultChanged: if (smsResult === true && message.text === sent) message.text = ""
  function when(ms) { var d = new Date(ms), n = new Date(); return Qt.locale(Commons.I18n.formatLocale).toString(d, d.toDateString() === n.toDateString() ? "HH:mm" : "d MMM") }
  readonly property var notes: Array.isArray(phone.notes) ? phone.notes : []
  property string replying: ""
  property var answering: null        // a copy, so a status change never touches the text being typed
  property bool replyFailed: false
  function startReply(id) {
    for (var i = 0; i < notes.length; i++) if (notes[i].id === id && notes[i].reply === true) {
      if (!answering || answering.id !== id) answer.text = ""
      answering = notes[i]; replyFailed = false; replying = id; popupOpen = true; focusSoon.restart()
      return
    }
    popupOpen = true
  }
  property bool allNotes: false
  function request(o) { talk.line = JSON.stringify(o); talk.running = true }
  Process {
    id: talk
    property string line: ""
    command: [root.program, "request"]
    stdinEnabled: true
    onStarted: { write(line + "\n"); line = "" }
    onExited: function(code) {
      if (root.replying === "") return
      if (code === 0) { answer.text = ""; root.close() } else root.replyFailed = true
    }
  }
  readonly property var ask: phone.ask || null
  readonly property var transfer: phone.transfer || null
  readonly property bool busy: transfer !== null && (transfer.state === "waiting" || transfer.state === "moving")
  function what(t) { return t.count > 1 ? strings.tn("files", t.count).arg(Commons.I18n.formatNumber(t.count)) : String(t.name) }

  Translations { id: strings; directory: Qt.resolvedUrl("i18n") }

  Process {
    id: watch
    command: ["sh", "-c", "[ -x \"$0\" ] || exit 127; exec \"$0\" watch", root.program]
    running: root.live
    stdout: SplitParser { onRead: function(line) { root.service = true; root.missing = false; root.json = line } }
    onExited: function(code) { root.service = false; root.missing = code === 127; root.json = ""; if (root.live) again.start() }
  }
  Timer { id: again; interval: 5000; onTriggered: watch.running = root.live }

  IpcHandler {
    target: "perch"
    function toggle(): void { if (root.popupOpen) root.close(); else root.popupOpen = true }
    function reply(id: string): void { root.startReply(id) }
  }

  WidgetButton {
    id: button
    anchors.fill: parent
    bar: root.bar
    text: "󰄜" + (root.phone.connected && typeof root.phone.battery === "number" ? " " + Commons.I18n.formatNumber(root.phone.battery) + "%" : "")
    dimmed: !root.phone.connected
    active: root.low || root.phone.ringing === true || root.ask !== null || root.call !== null
    tooltipText: strings.t(root.phone.connected ? "tooltip.on" : root.phone.paired ? "tooltip.off" : "tooltip.none")
    DropArea { anchors.fill: parent; keys: ["text/uri-list"]; onEntered: root.popupOpen = true; onDropped: function(d) { root.sendFiles(d.urls); d.accept(Qt.CopyAction) } }
    onPressed: function(mouseButton) { if (root.popupOpen) root.close(); else root.popupOpen = true }
  }

  component Words: Text {
    textFormat: Text.PlainText
    width: parent ? parent.width : implicitWidth
    horizontalAlignment: Text.AlignLeft
    wrapMode: Text.Wrap
    color: Commons.Color.popups.text
    font.family: Style.font.family
    font.pixelSize: Style.font.body
  }
  component Quiet: Words { opacity: 0.6 }
  component Rule: Rectangle { width: parent ? parent.width : 0; height: 1; color: Qt.alpha(Commons.Color.popups.text, 0.2) }
  component Usage: Rectangle {
    property real part: 0
    property color fill: Commons.Color.accent
    width: parent ? parent.width : 0; height: Style.space(4)
    color: Qt.alpha(Commons.Color.popups.text, 0.2)
    Rectangle { anchors.left: parent.left; width: parent.width * Math.max(0, Math.min(1, parent.part)); height: parent.height; color: parent.fill }
  }
  // A square key. The selected one is filled, like in Flea.
  component Key: Rectangle {
    id: key
    property string text: ""
    property bool selected: false
    signal clicked()
    width: word.implicitWidth + Style.space(24)
    height: word.implicitHeight + Style.space(14)
    color: selected ? Commons.Color.accent : Qt.alpha(Commons.Color.accent, area.containsMouse ? 0.18 : 0)
    opacity: area.pressed ? 0.7 : 1
    border.width: 1
    border.color: selected || area.containsMouse ? Commons.Color.accent : Qt.alpha(Commons.Color.popups.text, 0.3)
    Accessible.role: Accessible.Button
    Accessible.name: text
    Words { id: word; anchors.centerIn: parent; width: Math.min(implicitWidth, key.parent ? key.parent.width - Style.space(12) : implicitWidth); horizontalAlignment: Text.AlignHCenter; elide: Text.ElideRight; wrapMode: Text.NoWrap; text: key.text; font.bold: key.selected; color: key.selected ? Commons.Color.popups.background : Commons.Color.popups.text }
    MouseArea { id: area; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onClicked: key.clicked() }
  }
  // A small word to press, for the actions of one row
  component Tap: Words {
    id: tap
    signal clicked()
    width: implicitWidth
    wrapMode: Text.NoWrap
    color: tapArea.containsMouse ? Commons.Color.accent : Commons.Color.popups.text
    opacity: tapArea.containsMouse ? 1 : 0.6
    Accessible.role: Accessible.Button
    Accessible.name: text
    MouseArea { id: tapArea; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onClicked: tap.clicked() }
  }
  component Press: Key { width: parent ? parent.width : implicitWidth }

  // KeyboardPanel, not PopupCard: only this one receives keys, and Reply needs typing.
  KeyboardPanel {
    id: popup
    anchorItem: button
    focusTarget: keys
    bar: root.bar
    owner: root
    open: root.popupOpen
    contentWidth: popup.fittedContentWidth(Style.space(330))
    contentHeight: popup.fittedContentHeight(column.implicitHeight)

    FocusScope {
      id: keys
      anchors.fill: parent
      Keys.onEscapePressed: if (root.messages) root.closeMessages(); else if (root.replying !== "") root.replying = ""; else root.close()
      Keys.onPressed: function(e) {
        if (!grid.visible) return
        var side = Commons.I18n.rightToLeft ? -1 : 1
        var by = e.key === Qt.Key_Left ? -side : e.key === Qt.Key_Right ? side : e.key === Qt.Key_Up ? -3 : e.key === Qt.Key_Down ? 3 : 0
        if (by !== 0) root.move(by)
        else if (e.key === Qt.Key_Return || e.key === Qt.Key_Enter) root.act(root.cursor)
        else return
        e.accepted = true
      }

    // On a small screen the popup can be longer than the space for it. Then it scrolls.
    Flickable {
    anchors.fill: parent
    contentHeight: column.implicitHeight
    interactive: contentHeight > height + 1
    boundsBehavior: Flickable.StopAtBounds
    clip: true
    Column {
      id: column
      width: parent.width
      spacing: Style.space(10)

      // Where you are, like the path in a file manager
      Item {
        width: parent.width
        height: path.implicitHeight
        Row {
          id: path
          LayoutMirroring.enabled: false
          LayoutMirroring.childrenInherit: true
          anchors.left: parent.left
          spacing: Style.space(8)
          Words { width: implicitWidth; text: "󰄜"; color: Commons.Color.accent }
          Row {
            Quiet { width: implicitWidth; text: "~/" + (root.messages ? root.folder(root.phone.phone) + "/" : "") }
            Words { width: Math.min(implicitWidth, Style.space(170)); elide: Text.ElideRight; wrapMode: Text.NoWrap; font.bold: true; text: root.pairing !== null ? "pair" : root.messages ? "messages" : root.phone.paired ? root.folder(root.phone.phone) : "perch" }
          }
        }
        Words {
          anchors.right: parent.right
          width: implicitWidth
          text: root.phone.connected && typeof root.phone.battery === "number" ? Commons.I18n.formatNumber(root.phone.battery) + "%" : ""
          color: root.low ? Commons.Color.urgent : Commons.Color.popups.text
        }
      }
      Rule {}

      // Pairing
      Column {
        visible: root.pairing !== null
        width: parent.width
        spacing: Style.space(10)
        Words {
          text: strings.t(root.pairing && root.pairing.number ? "pair.number" : "pair.scan")
          font.pixelSize: Style.font.subtitle
          font.bold: true
        }
        Rectangle {
          visible: root.pairing !== null && !root.pairing.number
          width: parent.width; height: width
          color: "#ffffff"
          Canvas {
            id: code
            anchors.fill: parent
            anchors.margins: parent.width * 0.08
            property var rows: root.pairing && Array.isArray(root.pairing.qr) ? root.pairing.qr : []
            onRowsChanged: requestPaint()
            onWidthChanged: requestPaint()
            onPaint: {
              var c = getContext("2d"); c.reset()
              var n = rows.length; if (n < 1 || n > 177) return
              var s = Math.floor(width / n), o = Math.floor((width - s * n) / 2)
              c.fillStyle = "#000000"
              for (var y = 0; y < n; y++) for (var x = 0; x < n; x++) if (rows[y].charAt(x) === "1") c.fillRect(o + x * s, o + y * s, s, s)
            }
          }
        }
        Words {
          visible: root.pairing !== null && !!root.pairing.number
          text: root.pairing && root.pairing.number ? String(root.pairing.number).slice(0, 3) + " " + String(root.pairing.number).slice(3, 6) : ""
          horizontalAlignment: Text.AlignHCenter
          color: Commons.Color.accent
          font.pixelSize: Style.space(44)
          font.bold: true
        }
        Words { text: strings.t(root.pairing && root.pairing.number ? "pair.answer" : "pair.time") }
        Press { text: strings.t("cancel"); onClicked: root.send("cancel") }
      }

      // A call
      Column {
        visible: root.call !== null
        width: parent.width
        spacing: Style.space(8)
        Words { text: root.call ? strings.t(root.call.state === "ringing" ? "call.ringing" : root.call.here ? "call.here" : "call.phone") : "" }
        Words { text: root.call ? String(root.call.name || root.call.number || strings.t("call.unknown")) : ""; font.pixelSize: Style.font.subtitle; font.bold: true }
        Words { visible: text !== ""; text: !root.call ? "" : root.call.app ? String(root.call.app) : root.call.name ? String(root.call.number) : "" }
        Words { visible: root.call !== null && root.call.state === "ringing" && root.call.can_answer !== true; text: strings.t("call.onphone") }
        Press { visible: root.call !== null && root.call.state === "ringing" && root.call.can_answer === true; text: strings.t("call.answer"); selected: true; onClicked: root.send("call-answer") }
        Press { visible: root.call !== null && root.call.state === "active" && root.call.app !== "" && root.phone.via === "wifi" && !root.phone.show; text: strings.t("call.video"); onClicked: { root.send("screen"); root.close() } }
        Press { visible: root.call !== null && root.call.here === true; text: strings.t("call.move"); onClicked: root.send("call-to-phone") }
        Press { visible: root.call !== null && root.call.can_end === true; text: strings.t(root.call && root.call.state === "ringing" ? "refuse" : "call.end"); onClicked: root.send("call-end") }
      }

      // Messages
      Column {
        visible: root.messages && root.pairing === null
        width: parent.width
        spacing: Style.space(8)
        Row {
          width: parent.width
          spacing: Style.space(8)
          Key { id: backButton; text: strings.t("back"); onClicked: { message.text = ""; if (root.thread_) root.send("sms-list"); else root.closeMessages() } }
          Words { width: parent.width - backButton.width - Style.space(8); anchors.verticalCenter: parent.verticalCenter; text: root.thread_ ? String(root.thread_.name) : strings.t("messages"); font.bold: true; elide: Text.ElideRight; wrapMode: Text.NoWrap }
        }
        Words { visible: root.phone.sms === null && !root.thread_; text: strings.t("loading") }
        ListView {
          visible: !root.thread_
          width: parent.width
          height: visible ? Math.min(contentHeight, Style.space(400)) : 0
          clip: true
          model: Array.isArray(root.phone.sms) && !root.thread_ ? root.phone.sms : []
          delegate: Item {
            id: row
            required property var modelData
            width: ListView.view.width
            height: lines.implicitHeight + Style.space(14)
            Rectangle { anchors.fill: parent; color: rowMouse.containsMouse ? Qt.alpha(Commons.Color.popups.text, 0.1) : "transparent" }
            Column {
              id: lines
              anchors.verticalCenter: parent.verticalCenter
              x: Style.space(6); width: parent.width - Style.space(12)
              Row {
                width: parent.width
                Words { width: parent.width - day.width; text: String(row.modelData.name); font.bold: true; elide: Text.ElideRight; wrapMode: Text.NoWrap; color: row.modelData.unread === true ? Commons.Color.accent : Commons.Color.popups.text }
                Words { id: day; width: implicitWidth; text: root.when(row.modelData.time) }
              }
              Words { text: String(row.modelData.text).replace(/\s+/g, " "); elide: Text.ElideRight; wrapMode: Text.NoWrap }
            }
            MouseArea { id: rowMouse; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onClicked: { root.send("sms-open", row.modelData.id); messageFocus.restart() } }
          }
        }
        ListView {
          id: thread
          visible: root.thread_ !== null
          width: parent.width
          height: visible ? Math.min(contentHeight, Style.space(360)) : 0
          clip: true
          spacing: Style.space(6)
          model: root.thread_ && Array.isArray(root.thread_.list) ? root.thread_.list : []
          onCountChanged: Qt.callLater(positionViewAtEnd)
          onVisibleChanged: Qt.callLater(positionViewAtEnd)
          delegate: Item {
            id: bubble
            required property var modelData
            width: ListView.view.width
            height: box.height
            Rectangle {
              id: box
              readonly property bool mine: bubble.modelData.mine === true
              width: Math.min(parent.width * 0.86, Math.max(body.implicitWidth, stamp.implicitWidth) + Style.space(16))
              height: body.implicitHeight + stamp.implicitHeight + Style.space(12)
              anchors.right: mine ? parent.right : undefined
              anchors.left: mine ? undefined : parent.left
              color: Qt.alpha(mine ? Commons.Color.accent : Commons.Color.popups.text, mine ? 0.25 : 0.1)
              Words { id: body; x: Style.space(8); y: Style.space(5); width: box.width - Style.space(16); text: String(bubble.modelData.text) }
              Words { id: stamp; x: Style.space(8); anchors.top: body.bottom; width: box.width - Style.space(16); opacity: 0.7; font.pixelSize: Style.font.body * 0.85; text: bubble.modelData.failed === true ? strings.t("sms.failed") : root.when(bubble.modelData.time) }
            }
          }
        }
        TextField {
          id: message
          visible: root.thread_ !== null && root.thread_.reply === true
          width: parent.width
          foreground: Commons.Color.popups.text
          placeholderText: strings.t("reply.hint")
          maximumLength: 1000
          onAccepted: root.sendMessage()
        }
        Timer { id: messageFocus; interval: 500; onTriggered: if (message.visible) message.forceActiveFocus() }
        Words { visible: root.thread_ !== null && root.thread_.reply !== true; text: strings.t("sms.noreply") }
        Words { visible: root.smsResult === false; text: strings.t("sms.notsent"); color: Commons.Color.urgent }
      }

      // The phone
      Column {
        visible: root.pairing === null && !root.messages
        width: parent.width
        spacing: Style.space(10)
        Column {
          visible: root.missing || root.outdated
          width: parent.width
          spacing: Style.space(8)
          Words { text: strings.t(root.missing ? "setup.title" : "setup.old"); font.bold: true }
          Quiet { text: strings.t("setup.body") }
          Press { text: strings.t(root.missing ? "setup.go" : "setup.update"); selected: true; onClicked: root.setup() }
        }
        Usage {
          visible: root.phone.connected === true && typeof root.phone.battery === "number"
          part: (root.phone.battery || 0) / 100
          fill: root.low ? Commons.Color.urgent : Commons.Color.accent
        }
        Words { visible: root.service && !root.phone.paired; text: strings.t("title.none"); font.bold: true }
        Quiet {
          visible: !root.missing
          text: strings.t(!root.service ? "state.service" : !root.phone.paired ? "body.none" : !root.phone.connected ? "state.off" : root.phone.charging ? (root.phone.via === "bluetooth" ? "state.charging.bt" : "state.charging") : (root.phone.via === "bluetooth" ? "state.on.bt" : "state.on"))
        }

        // A file from the phone waits for an answer
        Column {
          visible: root.ask !== null
          width: parent.width
          spacing: Style.space(8)
          Words { text: root.ask ? strings.t("ask").arg(root.what(root.ask)) : ""; font.bold: true }
          Words { visible: text !== ""; text: root.ask ? root.size(root.ask.size) : "" }
          Press { text: strings.t("save"); selected: true; onClicked: root.send("accept", root.ask.id) }
          Press { text: strings.t("refuse"); onClicked: root.send("refuse", root.ask.id) }
        }

        // A running or finished transfer
        Column {
          visible: root.transfer !== null && root.ask === null
          width: parent.width
          spacing: Style.space(8)
          Words { text: root.transfer ? strings.t("move." + (root.transfer.out ? "out." : "in.") + root.transfer.state) : ""; font.bold: true }
          Words { text: root.transfer ? root.what(root.transfer) : ""; elide: Text.ElideMiddle; wrapMode: Text.NoWrap }
          Usage { visible: root.transfer !== null && root.transfer.state === "moving" && root.transfer.size > 0; part: root.transfer && root.transfer.size > 0 ? root.transfer.done / root.transfer.size : 0 }
          Press { text: strings.t(root.busy ? "cancel" : "clear"); onClicked: root.send("stop") }
        }

        Press {
          visible: root.phone.ringing_here === true
          text: strings.t("quiet")
          selected: true
          onClicked: root.send("quiet")
        }
        Grid {
          id: grid
          visible: root.phone.connected === true && root.replying === ""
          columns: 3
          width: parent.width
          Repeater {
            model: root.features
            Rectangle {
              id: cell
              required property string modelData
              readonly property bool here: root.cursor === modelData
              visible: root.has(modelData)
              width: Math.floor(grid.width / 3); height: Style.space(78)
              color: Qt.alpha(Commons.Color.accent, here ? 0.22 : root.on(modelData) ? 0.12 : 0)
              border.width: here ? 1 : 0
              border.color: Commons.Color.accent
              Accessible.role: Accessible.Button
              Accessible.name: root.hint(modelData)
              Column {
                anchors.centerIn: parent
                width: parent.width - Style.space(8)
                spacing: Style.space(6)
                Words { text: root.icons[cell.modelData]; font.pixelSize: Style.space(26); horizontalAlignment: Text.AlignHCenter; opacity: cell.here || root.on(cell.modelData) ? 1 : 0.6; color: cell.here || root.on(cell.modelData) ? Commons.Color.accent : Commons.Color.popups.text }
                Words { text: strings.t("f." + cell.modelData); horizontalAlignment: Text.AlignHCenter; elide: Text.ElideRight; wrapMode: Text.NoWrap }
              }
              MouseArea { anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onEntered: root.cursor = cell.modelData; onClicked: root.act(cell.modelData) }
            }
          }
        }

        // Answering one message
        Column {
          visible: root.replying !== ""
          width: parent.width
          spacing: Style.space(6)
          Words { text: root.answering ? (root.answering.title ? root.answering.title + " (" + root.answering.app + ")" : root.answering.app) : ""; font.bold: true; elide: Text.ElideRight; wrapMode: Text.NoWrap }
          Words { text: root.answering ? String(root.answering.text) : ""; maximumLineCount: 8; elide: Text.ElideRight }
          TextField {
            id: answer
            width: parent.width
            foreground: Commons.Color.popups.text
            placeholderText: strings.t("reply.hint")
            maximumLength: 2000
            onAccepted: root.sendAnswer()
          }
          Timer { id: focusSoon; interval: 150; onTriggered: answer.forceActiveFocus() }
          Words { visible: root.replyFailed; text: strings.t("reply.failed"); color: Commons.Color.urgent }
          Row {
            spacing: Style.space(8)
            Key { text: strings.t("send.answer"); selected: true; onClicked: root.sendAnswer() }
            Key { text: strings.t("cancel"); onClicked: root.replying = "" }
          }
        }

        // Phone notifications, newest first
        Rule { visible: root.notes.length > 0 && root.replying === "" }
        Quiet { visible: root.notes.length > 0 && root.replying === ""; text: strings.t("notes") }
        Repeater {
          model: root.replying !== "" ? [] : root.notes.slice(0, root.allNotes ? 8 : 3)
          Column {
            id: note
            required property var modelData
            width: parent.width
            spacing: Style.space(4)
            Row {
              width: parent.width
              spacing: Style.space(12)
              Words { width: parent.width - acts.width - parent.spacing; text: note.modelData.title ? note.modelData.title + " (" + note.modelData.app + ")" : note.modelData.app; font.bold: true; elide: Text.ElideRight; wrapMode: Text.NoWrap }
              Row {
                id: acts
                spacing: Style.space(12)
                Tap { visible: note.modelData.reply === true; text: strings.t("reply"); onClicked: root.startReply(note.modelData.id) }
                Tap { text: strings.t("dismiss"); onClicked: root.send("dismiss", note.modelData.id) }
              }
            }
            Words { visible: text !== ""; text: String(note.modelData.text); maximumLineCount: 2; elide: Text.ElideRight }
          }
        }
        Row {
          visible: root.notes.length > 0 && root.replying === ""
          spacing: Style.space(8)
          Key { visible: root.notes.length > 3; text: strings.t(root.allNotes ? "notes.less" : "notes.more"); onClicked: root.allNotes = !root.allNotes }
          Key { text: strings.t("notes.clear"); onClicked: root.request({ cmd: "dismiss-all" }) }
        }
        Press {
          visible: root.service && !root.phone.paired
          text: strings.t("pair")
          selected: true
          onClicked: root.send("pair")
        }
      }

      // The status bar: what the cursor does, and how the phone is connected
      Rule { visible: status.visible }
      Item {
        id: status
        visible: root.pairing === null && !root.messages && root.phone.paired === true
        width: parent.width
        height: hintText.implicitHeight
        Quiet { id: hintText; anchors.left: parent.left; width: parent.width - unpair.width - Style.space(10); elide: Text.ElideRight; wrapMode: Text.NoWrap; text: grid.visible && root.has(root.cursor) ? root.hint(root.cursor) : "" }
        Words {
          id: unpair
          anchors.right: parent.right
          width: implicitWidth
          text: strings.t(root.removing ? "remove.sure" : "f.remove")
          opacity: root.removing || forget.containsMouse ? 1 : 0.6
          color: root.removing ? Commons.Color.urgent : Commons.Color.popups.text
          MouseArea { id: forget; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onClicked: { if (root.removing) { root.removing = false; root.send("unpair") } else root.removing = true } }
        }
      }
    }
    }
    // Files can be dropped anywhere on the open popup.
    DropArea { anchors.fill: parent; enabled: root.has("send"); keys: ["text/uri-list"]; onEntered: root.cursor = "send"; onDropped: function(d) { root.sendFiles(d.urls); d.accept(Qt.CopyAction) } }
    }
  }
}
