import { useSyncExternalStore } from 'react';

/** Something the screens watch: a state that is replaced whole, and who to tell. */
export class Store<State extends object> {
  private readonly listeners = new Set<() => void>();
  constructor(public state: State) {}
  subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  read = () => this.state;
  set(change: Partial<State>) {
    this.state = { ...this.state, ...change };
    this.listeners.forEach((listener) => listener());
  }
}
export const useStore = <State extends object>(store: { subscribe: (listener: () => void) => () => void; read: () => State }) => useSyncExternalStore(store.subscribe, store.read);
