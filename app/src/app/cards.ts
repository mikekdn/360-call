import { Store } from '../core/store';
import type { IconName } from '../ui/icons';

export type Input = { hint: string; value?: string; longest?: number; secret?: boolean; email?: boolean };
export type Choice = {
  label: string;
  /** main: green. danger: red. */
  style?: 'main' | 'danger';
  like?: string;
  /** What is behind it, in a second line; it leads to a card of its own. */
  more?: string;
  chosen?: boolean;
  press: (typed: string[]) => unknown;
};
/** A large square button with a picture. */
export type Tile = { id: string; icon: IconName; label: string; on?: boolean; press: () => unknown };
/** A question or a menu in the middle of the screen, or, with [tiles], at the bottom of it. */
export type Card = { title?: string; text?: string; tiles?: Tile[]; inputs?: Input[]; choices: Choice[]; /** False: only a choice closes it. */ canDismiss?: boolean };

class Cards extends Store<{ card: Card | null; id: number; problem: string; busy: boolean; text: string }> {
  show(card: Card): number {
    this.set({ card, id: this.state.id + 1, problem: '', busy: false, text: card.text ?? '' });
    return this.state.id;
  }
  /** Closes it, or, given a number, only if it is still that one. */
  close = (id?: number) => { if (id === undefined || id === this.state.id) this.set({ card: null, problem: '', busy: false }); };
  problem(problem: string) { this.set({ problem }); }
  /** Runs [work] with the card held still. What it gives back, or throws, is shown as the problem. */
  async work(work: () => Promise<string | void>) {
    if (this.state.busy) return;
    const { id } = this.state;
    this.set({ busy: true, problem: '' });
    const problem = await work().catch((error: Error) => error.message);
    if (id === this.state.id) this.set({ busy: false, problem: problem ?? '' });
  }
  tell(title: string, text: string) { this.show({ title, text, choices: [{ label: 'OK', press: () => this.close() }] }); }
}
export const cards = new Cards({ card: null, id: 0, problem: '', busy: false, text: '' });
