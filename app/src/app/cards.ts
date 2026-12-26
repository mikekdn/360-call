import { Store } from '../core/store';

export type Input = { hint: string; value?: string; longest?: number; secret?: boolean; email?: boolean };
export type Choice = {
  label: string;
  /** main: green. danger: red. */
  style?: 'main' | 'danger';
  like?: string;
  chosen?: boolean;
  press: (typed: string[]) => unknown;
};
/** A question or a menu in the middle of the screen. */
export type Card = { title?: string; text?: string; inputs?: Input[]; choices: Choice[]; /** False: only a choice closes it. */ canDismiss?: boolean };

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
