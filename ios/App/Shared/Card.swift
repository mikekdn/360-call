import SwiftUI

/// The one small card behind every menu and question, as on the web page: a title, a line of
/// text, boxes to type in and buttons, in that order.
struct Card: Identifiable {
    struct Input {
        var hint: String
        var value = ""
        var secret = false
        var longest = 100
    }

    enum Style { case plain, main, danger }

    struct Choice: Identifiable {
        let id = UUID()
        var label: String
        var style = Style.plain
        /// A like to draw in place of words.
        var like: String?
        var chosen = false
        var act: @MainActor (_ typed: [String]) -> Void
    }

    let id = UUID()
    var title = ""
    var text = ""
    var inputs: [Input] = []
    var choices: [Choice] = []
    /// False for a card that has to be answered.
    var canDismiss = true
}

/// Shows one card at a time, over whatever is on screen.
@MainActor
final class Cards: ObservableObject {
    @Published private(set) var card: Card?
    /// What needs putting right in what was typed.
    @Published var problem = ""
    @Published var text = ""

    func show(_ card: Card) {
        problem = ""
        text = card.text
        self.card = card
    }

    func close() { card = nil }

    /// Closes the card with this id, if it is still the one on show.
    func close(_ id: UUID) { if card?.id == id { card = nil } }
}

struct CardView: View {
    @EnvironmentObject private var cards: Cards
    let card: Card
    @State private var typed: [String]
    @FocusState private var focused: Int?
    @State private var height: CGFloat = 600

    init(card: Card) {
        self.card = card
        _typed = State(initialValue: card.inputs.map(\.value))
    }

    private var isIcons: Bool { !card.choices.isEmpty && card.choices.allSatisfy { $0.like != nil } }

    var body: some View {
        ZStack {
            Color.black.opacity(0.4)
                .ignoresSafeArea()
                .onTapGesture { if card.canDismiss { cards.close() } }
            // As tall as what is in it; it scrolls when that is more than there is room for.
            ScrollView {
                contents.background(GeometryReader { space in
                    Color.clear
                        .onAppear { height = space.size.height }
                        .onChange(of: space.size.height) { _, now in height = now }
                })
            }
            .scrollBounceBehavior(.basedOnSize)
            .frame(maxWidth: 360, maxHeight: height)
            .background(Theme.card)
            .clipShape(RoundedRectangle(cornerRadius: 28))
            .overlay(RoundedRectangle(cornerRadius: 28).stroke(Color.white.opacity(0.2)))
            .shadow(color: .black.opacity(0.45), radius: 24, y: 18)
            .padding(20)
        }
        .foregroundColor(.white)
        .onAppear { focused = card.inputs.firstIndex { $0.value.isEmpty } }
    }

    private var contents: some View {
        VStack(alignment: .leading, spacing: 10) {
            if !card.title.isEmpty {
                Text(card.title).font(.system(size: 20, weight: .bold)).padding(.horizontal, 6)
            }
            if !cards.text.isEmpty {
                Text(cards.text).opacity(0.8).padding(.horizontal, 6).padding(.bottom, 6)
            }
            ForEach(card.inputs.indices, id: \.self) { box($0) }
            if !cards.problem.isEmpty {
                Text(cards.problem).foregroundColor(Theme.problem).padding(.horizontal, 6)
            }
            if isIcons {
                HStack(spacing: 6) {
                    ForEach(card.choices) { choice in
                        Button { choice.act([]) } label: {
                            LikeIcon(like: choice.like ?? "", size: 30)
                                .frame(width: 56, height: 56)
                                .background(Circle().fill(Color.white.opacity(choice.chosen ? 0.4 : 0.15)))
                        }
                        .accessibilityLabel(choice.label)
                    }
                }
                .frame(maxWidth: .infinity)
            } else {
                ForEach(card.choices) { button($0) }
            }
        }
        .padding(22)
    }

    private func press(_ choice: Card.Choice) {
        choice.act(typed.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) })
    }

    private func submit(_ index: Int) {
        if index + 1 < card.inputs.count { focused = index + 1 } else if let main = card.choices.first(where: { $0.style == .main }) { press(main) }
    }

    @ViewBuilder
    private func box(_ index: Int) -> some View {
        let input = card.inputs[index]
        Group {
            if input.secret {
                SecureField("", text: $typed[index], prompt: Text(input.hint).foregroundColor(.white.opacity(0.6)))
            } else {
                TextField("", text: $typed[index], prompt: Text(input.hint).foregroundColor(.white.opacity(0.6)))
            }
        }
        .focused($focused, equals: index)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
        .submitLabel(index + 1 < card.inputs.count ? .next : .go)
        .onSubmit { submit(index) }
        .onChange(of: typed[index]) { _, now in if now.count > input.longest { typed[index] = String(now.prefix(input.longest)) } }
        .padding(.horizontal, 18)
        .frame(height: 48)
        .background(Capsule().fill(Color.white.opacity(0.15)))
    }

    private func button(_ choice: Card.Choice) -> some View {
        Button { press(choice) } label: {
            Text(choice.label)
                .fontWeight(choice.style == .main ? .semibold : .regular)
                .lineLimit(1)
                .padding(.horizontal, 16)
                .frame(maxWidth: .infinity)
                .frame(height: 48)
                .background(Capsule().fill(choice.style == .main ? Theme.go : Color.white.opacity(0.15)))
        }
        .foregroundColor(choice.style == .danger ? Theme.problem : .white)
    }
}
