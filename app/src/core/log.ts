/**
 * What the app did, for finding out later why something went wrong. Kept between starts and small
 * (src/ui/logFile.ts writes it down). It says what happened, never what was said or shown: no
 * passwords, keys, chat, names, pictures or addresses go in, and cleaned() takes out any that an
 * error message brings along.
 */
const MOST = 60_000;

export const cleaned = (text: string) => text
  .replace(/\b[a-z][a-z0-9+.-]*:\/\/\S+/gi, '<address>')
  .replace(/\b\d{1,3}(\.\d{1,3}){3}(:\d+)?\b/g, '<address>')
  .replace(/\b(?:[0-9a-f]{0,4}:){3,}[0-9a-f]{0,4}\b/gi, '<address>')
  .replace(/\b(?:[a-z0-9-]+\.)+(?:org|com|net|io|dev|app|me|local|home|lan)\b(:\d+)?/gi, '<address>')
  .replace(/\b[A-Za-z0-9_-]{20,}\b/g, '<key>');

export class Log {
  private lines: string[] = [];
  private size = 0;
  private last = { words: '', times: 0 };
  /** Writes one more line down, or (fresh) everything anew because the oldest half was dropped. */
  keep: ((text: string, fresh: boolean) => void) | null = null;

  /** What an earlier run of the app left behind. */
  begin(before: string) {
    this.lines = before ? before.replace(/\n$/, '').split('\n') : [];
    this.size = before.length;
  }

  note(about: string, what: string) {
    const words = cleaned(`${about}: ${what}`.replace(/\s*\n\s*/g, ' | ')).slice(0, 2000);
    // Something tried again and again is written once, and how often it was when something else happens.
    if (words === this.last.words) { this.last.times += 1; return; }
    if (this.last.times) this.add(`(the line above ${this.last.times} more times)`);
    this.last = { words, times: 0 };
    this.add(words);
  }

  text() { return this.lines.join('\n') + (this.last.times ? `\n(the line above ${this.last.times} more times)` : ''); }
  /** The end of it, for a report with a limit. */
  end(most: number) { return this.text().slice(-most); }

  private add(words: string) {
    const line = `${new Date().toISOString().replace('T', ' ').slice(0, 23)}  ${words}`;
    this.lines.push(line);
    this.size += line.length + 1;
    const full = this.size > MOST;
    if (full) {
      while (this.size > MOST / 2) this.size -= this.lines.shift()!.length + 1;
    }
    this.keep?.(full ? `${this.lines.join('\n')}\n` : `${line}\n`, full);
  }
}

export const log = new Log();
