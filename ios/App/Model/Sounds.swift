import AVFoundation
import CallCore

/// Plays the app's own sounds.
@MainActor
final class Sounds {
    static let shared = Sounds()
    private var playing: [AVAudioPlayer] = []
    private var ringing: AVAudioPlayer?

    func ping() { play(Tones.ping()) }
    func pop() { play(Tones.pop()) }

    func startRinging() {
        ringing?.stop()
        ringing = try? AVAudioPlayer(data: Tones.ring())
        ringing?.numberOfLoops = -1
        ringing?.play()
    }

    func stopRinging() {
        ringing?.stop()
        ringing = nil
    }

    private func play(_ sound: Data) {
        guard let player = try? AVAudioPlayer(data: sound) else { return }
        playing.removeAll { !$0.isPlaying }
        playing.append(player) // a player that is let go of falls silent
        player.play()
    }
}
