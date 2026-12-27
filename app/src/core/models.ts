/** One line of a room's chat, as the server sends it. */
export type ChatMessage = {
  id: number;
  name: string;
  text: string;
  kind?: 'chat' | 'info' | 'ring';
  time?: number;
  /** The mark of the device that wrote it. */
  by?: string;
  size?: number;
  file?: { id: string; name: string; type: string; size: number; voice?: number };
  reply?: { id: number; name: string; text: string };
  reactions?: Record<string, string>;
  deleted?: boolean;
  edited?: boolean;
};

export type ChatNews = {
  messages: ChatMessage[];
  /** Messages that changed after they were sent, whole. */
  edits?: ChatMessage[];
  rev?: number;
  /** True while the server has older messages than the ones it gave. */
  more?: boolean;
  typing?: string[];
  /** The newest message each person has had on screen. */
  seen?: Record<string, number>;
  /** The same two by device, so that a person's other phone or page counts. Older servers leave them out. */
  typers?: Device[];
  seers?: Device[];
};
export type Device = { by?: string; name: string; id?: number };

/** A room as the list of rooms shows it. */
export type RoomPeek = { title: string; last?: { name: string; text: string; time: number } | null; unread: number };
/** A room an account may open, or one the server's owner may manage. */
export type ServerRoom = { name: string; title?: string; password?: string };
export type SignedIn = { name: string; key: string; rooms: ServerRoom[] };
/** What a server says about signing in with Google. (An older one says nothing of the app.) */
export type GoogleServer = { clientId?: string; app?: boolean };
/** A saved direction of the 360 view. */
export type Viewpoint = { name: string; yaw: number; pitch: number };

/** Who is in which place of a room, and how many are in its call. */
export type RoomPeople = {
  names: Record<string, string>;
  live: number;
  /** Everyone else in the call who sends from no place, and everyone else with the room open. Older servers leave them out. */
  others?: string[];
  around?: string[];
};

/** The room's shared direction, and who is turning it. */
export type LooksState = {
  version: number;
  yaw: number;
  pitch: number;
  /** What the sharp picture must reach to fill every viewer's screen. */
  tanH?: number;
  tanV?: number;
  viewers?: number;
  holder?: { id: string; name: string; kept?: boolean; locked?: boolean } | null;
};
