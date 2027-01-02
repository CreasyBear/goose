import Combine
import GooseAppState
import GooseBiohack
import SwiftUI
import UIKit

enum GooseFieldKind: Hashable, Sendable {
    case text
    /// An amount, a count, a weight: it takes the digits `GooseFormatter.takesDigits` takes, on every page, with or without a unit.
    case number
    /// The digits under a barcode. They are a name and not a number: no point and no unit, the zeros in front stay, and a screen
    /// reader says them one by one. It takes the digits `GooseFormatter.takesBarcode` takes, from the page too: a scanned code comes
    /// in by the same rule as a typed one. What is no digit is left out first.
    case barcode
    /// The same field with a search icon. Its placeholder says what it searches, so no label stands above it.
    case search
    /// A note, or what Goose is to read: 88 high, growing with the text to 160, and from there it scrolls inside. Return
    /// starts a new line, so there is no `submit`: the sheet's own button saves. It has no unit and no icon.
    case sentence

    fileprivate var hasUnit: Bool { self != .sentence && self != .barcode }

    fileprivate static func digits(in text: String) -> String { text.filter { $0.isASCII && $0.isNumber } }

    /// Whether a change can be refused, or taken in part.
    fileprivate var picksDigits: Bool { self == .number || self == .barcode }

    /// Under a field that refused a change.
    fileprivate var refusal: String? {
        switch self {
        case .number: return GooseFormatter.tooManyDigits
        case .barcode: return GooseFormatter.tooManyBarcodeDigits
        case .text, .search, .sentence: return nil
        }
    }

    /// What stands in the field after a change from `before` to `typed`, or nothing when the field refuses it. Every change by the user
    /// goes through here, so no page has a way round it.
    fileprivate func taken(_ typed: String, before: String) -> String? {
        switch self {
        case .number:
            return GooseFormatter.takesDigits(typed, before: before) ? typed : nil
        case .barcode:
            let digits = Self.digits(in: typed)
            return GooseFormatter.takesBarcode(digits, before: before) ? digits : nil
        case .text, .search, .sentence:
            return typed
        }
    }
}

/// The one text field: 52 high, black on a sheet, the label above it in Detail, the unit inside at the right. The twin of
/// `GooseField.kt`.
///
/// - **An empty field shows no number, not even a grey one.** `placeholder` takes words only, such as "Search". One with a
///   number in it is not drawn. A suggestion stands beside the field as a `GooseOption`, never in it.
/// - An empty field is not an error, and is not red. `error` is one line that says how to fix what was typed.
/// - `change` gets the text exactly as typed, a decimal comma too. `DoseAmountEntry` reads both.
/// - **A number has 12 digits at most.** `kind: .number` refuses a change with more, unless there were as many before. The text
///   stays as it was, and the line under the field says so until the next change. The page passes nothing for it.
/// - `onPage` is for a field that stands on the black page instead of on a sheet, such as a library's search.
/// - `opensKeyboard`: this field takes the focus as its `GooseSheet` opens, so a sheet that asks one thing needs no extra tap. It
///   does so once, and only a field that is there and not off at that moment. On a page it does nothing. One field of a sheet at
///   most. The caret stands after what is already in it. It needs an `id`, and without one it does nothing.
/// - `id` says which field this is, such as the id of the note it writes. The label does not: two notes both say "Note". Another id
///   in the same place is another field, and it gets nothing from the one before: no focus, no caret and no request for the
///   keyboard. What is new and has no id yet gets a fixed word, such as "new". Without an id, what stands in one place is one field.
struct GooseField: View {
    private let face: GooseFieldFace
    private let fieldID: String?

    init(label: String, text: String, placeholder: String = "", unit: String? = nil, error: String? = nil,
         kind: GooseFieldKind = .text, enabled: Bool = true, onPage: Bool = false, opensKeyboard: Bool = false,
         id: String? = nil, change: @escaping (String) -> Void, submit: (() -> Void)? = nil) {
        face = GooseFieldFace(label: label, text: text, placeholder: placeholder, unit: unit, error: error, kind: kind,
                              enabled: enabled, onPage: onPage, opensKeyboard: opensKeyboard && id != nil, change: change,
                              submit: submit)
        fieldID = id
    }

    /// The old call, for screens not rebuilt yet.
    init(model: FieldSpec, focus: FocusState<Bool>.Binding? = nil, send: @escaping Send) {
        face = GooseFieldFace(model: model, focus: focus, send: send)
        fieldID = nil
    }

    var body: some View {
        // Round the face and not inside it, so that the focus and the caret it keeps go with the id.
        if let fieldID { face.id(fieldID) } else { face }
    }
}

/// What `GooseField` draws, and all that it keeps.
private struct GooseFieldFace: View {
    private static let height: CGFloat = 52
    /// The least a finger needs, both ways.
    private static let tapTarget: CGFloat = 44
    private static let outlineWidth: CGFloat = 1.5
    private static let sentenceHeight: CGFloat = 88
    private static let sentenceMost: CGFloat = 160
    /// Above and under a sentence.
    private static let sentenceMargin: CGFloat = GooseSpacing.s16

    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.gooseSheetOpens) private var sheetOpens
    @FocusState private var ownFocus: Bool
    /// The field asked for the focus itself, and its caret is still to be set.
    @State private var asked = false
    @State private var editor = GooseFieldEditor()
    /// The text the field last took, from the user or from the page.
    @State private var stood = ""
    /// The changes refused since then. The line under the field says so while there are any.
    @State private var refusals = 0
    /// One line of what is typed, at the phone's text size.
    @ScaledMetric(relativeTo: .body) private var line: CGFloat = 22

    private let label: String
    private let showsLabel: Bool
    private let text: String
    private let placeholder: String
    private let unit: String?
    private let error: String?
    private let kind: GooseFieldKind
    private let enabled: Bool
    private let onPage: Bool
    private let opensKeyboard: Bool
    private let change: (String) -> Void
    private let submit: (() -> Void)?
    private let old: Old?

    /// What only the old call has: its test name, its caller's focus, and a button that empties the field.
    private struct Old {
        let id: String
        let focus: FocusState<Bool>.Binding?
    }

    init(label: String, text: String, placeholder: String, unit: String?, error: String?,
         kind: GooseFieldKind, enabled: Bool, onPage: Bool, opensKeyboard: Bool,
         change: @escaping (String) -> Void, submit: (() -> Void)?) {
        self.label = label
        showsLabel = kind != .search
        self.text = text
        self.placeholder = Self.wordsOnly(placeholder)
        self.unit = kind.hasUnit ? unit : nil
        self.error = error
        self.kind = kind
        self.enabled = enabled
        self.onPage = onPage
        self.opensKeyboard = opensKeyboard
        self.change = change
        self.submit = kind == .sentence ? nil : submit
        old = nil
    }

    /// From the old call. Its one text was both the label and the grey words inside. Now it stands
    /// above the field, or inside a search. One with a number in it was an example: it is only read aloud.
    init(model: FieldSpec, focus: FocusState<Bool>.Binding?, send: @escaping Send) {
        let search = model.kind == .search
        label = model.label
        showsLabel = !search && !Self.wordsOnly(model.label).isEmpty
        text = model.value
        placeholder = search ? Self.wordsOnly(model.label) : ""
        error = model.error
        switch model.kind {
        case .text: kind = .text
        case .numeric: kind = .number
        case .barcode: kind = .barcode
        case .search: kind = .search
        }
        unit = kind.hasUnit ? model.unit : nil
        enabled = model.enabled
        onPage = search
        opensKeyboard = false
        change = { value in
            if model.enabled { send(Event(id: model.id, operation: .edit(value))) }
        }
        submit = nil
        old = Old(id: model.id, focus: focus)
    }

    /// `words`, or nothing when there is a number in them. A digit inside a name, such as "CC0", is not a number.
    private static func wordsOnly(_ words: String) -> String {
        words.range(of: #"(?<![\p{L}\p{N}])[0-9]"#, options: .regularExpression) == nil ? words : ""
    }

    private var focus: FocusState<Bool>.Binding { old?.focus ?? $ownFocus }

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            if showsLabel {
                GooseText(label, role: .detail).accessibilityHidden(true)
            }
            box
            if let mistake {
                GooseText(mistake, role: .detail, color: .low)
            }
        }
        .disabled(!enabled)
    }

    private var box: some View {
        let shape = RoundedRectangle(cornerRadius: GooseRadius.fieldCorner, style: .continuous)
        return HStack(spacing: GooseSpacing.s8) {
            if kind == .search { GooseIconView(icon: .search, color: .textTertiary) }
            if kind == .sentence {
                GooseSentenceRoom(least: Self.sentenceHeight - 2 * Self.sentenceMargin, most: Self.sentenceRoom) { input }
            } else {
                input.frame(minHeight: Self.tapTarget)
            }
            if let unit {
                GooseText(unit, role: .body).accessibilityHidden(true)
            }
            if let old, enabled, !text.isEmpty { emptyButton(old) }
        }
        .padding(.leading, GooseSpacing.s16)
        .padding(.trailing, old != nil && enabled && !text.isEmpty ? 0 : GooseSpacing.s16)
        .padding(.vertical, kind == .sentence ? Self.sentenceMargin : GooseSpacing.s4)
        .frame(minHeight: kind == .sentence ? Self.sentenceHeight : Self.height, alignment: kind == .sentence ? .top : .center)
        .background(theme.color(onPage ? .raised : .page), in: shape)
        .overlay {
            if let outline {
                shape.strokeBorder(theme.color(outline), lineWidth: Self.outlineWidth).allowsHitTesting(false)
            }
        }
        .contentShape(shape)
        .onTapGesture { focus.wrappedValue = true }
    }

    private var outline: GooseColorRole? {
        if mistake != nil { return .low }
        return focus.wrappedValue ? .textPrimary : nil
    }

    private var mistake: String? { refusals > 0 && text == stood ? kind.refusal ?? error : error }

    /// UIKit has typed already when this is asked. So what the field does not take is written over at once, in the editor itself. The
    /// page never gets it, and SwiftUI is given `text` throughout.
    @MainActor private func take(_ typed: String) {
        guard typed != text else { return }
        if let taken = kind.taken(typed, before: text) {
            // Something can be left out on both sides of the caret, so it goes after the digits that were before it.
            if taken != typed { editor.write(taken, caret: GooseFieldKind.digits(in: editor.beforeCaret).count) }
            if kind.picksDigits { editor.noteSelection() }
            // Only what is no digit was typed, and the text is what it was.
            guard taken != text else { return }
            refusals = 0
            change(taken)
        } else {
            editor.putBack(text)
            // Another number each time, so SwiftUI draws the field again and gives the editor `text`, also after two in a row.
            refusals += 1
        }
    }

    /// The text is another one. A barcode that the page put in, such as a scanned one, is held to what the field takes, and the page
    /// is given back what stands. A number from a file may be longer than what is typed, so it stays.
    private func settle() {
        guard text != stood else { return }
        guard let taken = kind == .barcode ? kind.taken(text, before: stood) : text else {
            refusals += 1
            change(stood)
            return
        }
        refusals = 0
        if taken == text { stood = text } else { change(taken) }
    }

    private var input: some View {
        TextField(label, text: Binding(get: { text }, set: { typed in MainActor.assumeIsolated { take(typed) } }),
                  prompt: Text(verbatim: placeholder).foregroundStyle(theme.color(.textTertiary)),
                  axis: kind == .sentence ? .vertical : .horizontal)
            .lineLimit(kind == .sentence ? sentenceLines : nil)
            .gooseType(.rowTitle, color: enabled ? .textPrimary : .textTertiary)
            .modifier(GooseBarcodeDigits(isOn: kind == .barcode))
            .tint(theme.color(.textPrimary))
            .keyboardType(kind == .number ? .decimalPad : kind == .barcode ? .numberPad : .default)
            .submitLabel(kind == .search ? .search : kind == .sentence ? .return : .done)
            .onSubmit { submit?() }
            .focused(focus)
            .background { GooseFieldPlace(editor: editor).accessibilityHidden(true) }
            // A task and not `onAppear`: the field has to be in its sheet before it can take the focus.
            .task {
                guard opensKeyboard, enabled, sheetOpens else { return }
                asked = true
                focus.wrappedValue = true
            }
            .onReceive(Self.editingBegins) { began in
                guard asked else { return }
                // One turn later, when UIKit has put the caret where it wants it.
                Task { @MainActor in takeCaret(of: began.object) }
            }
            .onChange(of: text, initial: true) { was, _ in
                settle()
                // After what is in the field, also when the text comes only now.
                if was.isEmpty, editor.followsText { editor.caretToEnd() }
            }
            .onChange(of: focus.wrappedValue) { _, has in
                guard !has else {
                    if kind.picksDigits { editor.watchSelection() }
                    return
                }
                asked = false
                editor.followsText = false
                editor.forgetSelection()
            }
            .accessibilityLabel(Text(verbatim: label))
            .accessibilityHint(Text(verbatim: spokenUnit))
            .accessibilityIdentifier(old?.id ?? "")
    }

    /// What is left for the text of a sentence at its highest.
    private static let sentenceRoom = sentenceMost - 2 * sentenceMargin

    /// The lines that fill that room, the last one in part. It has no part in the height: `GooseSentenceRoom` has that.
    private var sentenceLines: Int { Int((Self.sentenceRoom / line).rounded(.up)) }

    private static let editingBegins = NotificationCenter.default.publisher(for: UITextField.textDidBeginEditingNotification)
        .merge(with: NotificationCenter.default.publisher(for: UITextView.textDidBeginEditingNotification))

    /// SwiftUI can place the caret only from iOS 18 on, so this asks UIKit. The notice comes for every field in every window, and only
    /// the one from this field's own editor counts.
    @MainActor private func takeCaret(of began: Any?) {
        guard asked, let input = editor.input, input === (began as? UIView) else { return }
        asked = false
        editor.followsText = true
        editor.caretToEnd()
    }

    private var spokenUnit: String { unit.map { GooseReadout(parts: [GooseReadoutPart(number: $0)]).spoken } ?? "" }

    private func emptyButton(_ old: Old) -> some View {
        Button { change("") } label: {
            GooseIconView(icon: .close, size: 16, color: .textTertiary)
                .frame(minWidth: Self.tapTarget, minHeight: Self.tapTarget)
                .contentShape(Rectangle())
        }
        .buttonStyle(GoosePressStyle())
        .accessibilityLabel("Clear \(label)")
        .accessibilityIdentifier("\(old.id).clear")
    }
}

/// As high as the text in it, from `least` to `most`, with the text at the top. A longer text gets `most` and scrolls inside, as
/// a text field with a vertical axis does when it does not fit.
private struct GooseSentenceRoom: Layout {
    let least: CGFloat
    let most: CGFloat

    private func height(_ text: LayoutSubview, width: CGFloat?) -> CGFloat {
        min(text.sizeThatFits(ProposedViewSize(width: width, height: nil)).height, most)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let text = subviews.first else { return .zero }
        return CGSize(width: proposal.width ?? text.sizeThatFits(.unspecified).width,
                      height: max(least, height(text, width: proposal.width)))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let text = subviews.first else { return }
        text.place(at: bounds.origin, anchor: .topLeading,
                   proposal: ProposedViewSize(width: bounds.width, height: height(text, width: bounds.width)))
    }
}

/// The digits of a barcode are as wide as each other, and are read aloud one by one.
private struct GooseBarcodeDigits: ViewModifier {
    let isOn: Bool

    func body(content: Content) -> some View {
        if isOn { content.monospacedDigit().speechSpellsOutCharacters() } else { content }
    }
}

/// What UIKit types into for one field, and the only thing here that touches it.
private final class GooseFieldEditor {
    /// Lies behind the field and is as large as its text.
    weak var place: UIView?
    /// The field took the focus itself, so its caret goes after text that comes only now.
    var followsText = false
    /// What was selected before the change that is being answered.
    private var selection: NSRange?
    private var watch: CFRunLoopObserver?

    /// This field's own text input, while it has the keyboard. SwiftUI draws what lies behind a field first and the field straight
    /// after it, so it is the first text input after `place`, going up from there. A field drawn over this one comes later, and one
    /// in another window or sheet is further up. When the first one does not stand in this place, nothing is touched. Looked for each
    /// time, because SwiftUI may make another one.
    @MainActor var input: (UIView & UITextInput)? {
        guard let place, let window = place.window else { return nil }
        let own = place.convert(place.bounds, to: window)
        var branch = place
        while let parent = branch.superview {
            let siblings = parent.subviews
            for next in siblings.dropFirst((siblings.firstIndex(of: branch) ?? siblings.count) + 1) {
                guard let first = Self.textInput(in: next) else { continue }
                let there = first.convert(first.bounds, to: window)
                return first.isFirstResponder && own.contains(CGPoint(x: there.midX, y: there.midY)) ? first : nil
            }
            branch = parent
        }
        return nil
    }

    @MainActor private static func textInput(in view: UIView) -> (UIView & UITextInput)? {
        if let input = view as? (UIView & UITextInput) { return input }
        for child in view.subviews {
            if let input = textInput(in: child) { return input }
        }
        return nil
    }

    /// Puts back what stood before a change that is refused, with the same characters selected.
    @MainActor func putBack(_ text: String) {
        guard let field = input as? UITextField, field.text != text else { return }
        let after = field.selectedTextRange.map { field.offset(from: $0.end, to: field.endOfDocument) } ?? 0
        let before = selection ?? NSRange(location: max(0, text.utf16.count - after), length: 0)
        field.text = text
        select(before, in: field)
    }

    /// Writes what is left of a change, with the caret after the first `caret` characters.
    @MainActor func write(_ text: String, caret: Int) {
        guard let field = input as? UITextField, field.text != text else { return }
        field.text = text
        select(NSRange(location: caret, length: 0), in: field)
    }

    /// What stands before the caret now.
    @MainActor var beforeCaret: String {
        guard let input, let end = input.selectedTextRange?.end,
              let range = input.textRange(from: input.beginningOfDocument, to: end) else { return "" }
        return input.text(in: range) ?? ""
    }

    @MainActor private func select(_ range: NSRange, in field: UITextField) {
        guard let start = field.position(from: field.beginningOfDocument, offset: range.location),
              let end = field.position(from: start, offset: range.length) else { return }
        field.selectedTextRange = field.textRange(from: start, to: end)
    }

    /// Keeps the selection in mind while the field has the keyboard. By the time a change is known, UIKit has moved it, and it tells
    /// the move only to the field's delegate, which is SwiftUI's. So it is read each time the app has nothing left to do: that is
    /// after every tap, and before the next key.
    @MainActor func watchSelection() {
        guard watch == nil else { return }
        let watch = CFRunLoopObserverCreateWithHandler(nil, CFRunLoopActivity.beforeWaiting.rawValue, true, 0) { [weak self] _, _ in
            MainActor.assumeIsolated { if let self { self.noteSelection() } }
        }
        CFRunLoopAddObserver(CFRunLoopGetMain(), watch, .commonModes)
        self.watch = watch
    }

    @MainActor func noteSelection() {
        guard let input, let range = input.selectedTextRange else {
            selection = nil
            return
        }
        selection = NSRange(location: input.offset(from: input.beginningOfDocument, to: range.start),
                            length: input.offset(from: range.start, to: range.end))
    }

    func forgetSelection() {
        if let watch { CFRunLoopObserverInvalidate(watch) }
        watch = nil
        selection = nil
    }

    deinit {
        if let watch { CFRunLoopObserverInvalidate(watch) }
    }

    @MainActor func caretToEnd() {
        guard let input else { return }
        input.selectedTextRange = input.textRange(from: input.endOfDocument, to: input.endOfDocument)
    }
}

/// Tells `GooseFieldEditor` where its field is. It draws nothing and takes no tap.
private struct GooseFieldPlace: UIViewRepresentable {
    let editor: GooseFieldEditor

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.isUserInteractionEnabled = false
        return view
    }

    func updateUIView(_ view: UIView, context: Context) { editor.place = view }
}

/// Two short numbers side by side, 12 apart, each with its label. They stack at larger text. Never for words.
struct GooseFieldPair<First: View, Second: View>: View {
    @Environment(\.dynamicTypeSize) private var textSize

    private let first: First
    private let second: Second

    init(@ViewBuilder first: () -> First, @ViewBuilder second: () -> Second) {
        self.first = first()
        self.second = second()
    }

    var body: some View {
        if textSize.isLargerThanTwoSteps {
            VStack(spacing: GooseSpacing.s16) {
                first
                second
            }
        } else {
            HStack(alignment: .top, spacing: GooseSpacing.s12) {
                first.frame(maxWidth: .infinity)
                second.frame(maxWidth: .infinity)
            }
        }
    }
}
