import { reactive, watch } from 'vue';
import { api } from './api';
import { compose, composeDirty, waitingDrafts } from './compose';
import { onCloseRequest, type CloseRequest } from './jolt';
import { moveState } from './mail';
import { composeToken, popout, showToast } from './ui';

// Closing a window, or quitting: asks before a message that was not sent is lost, and lets moves that are still on their way
// to the server finish first. Java holds the window open until it hears the answer (Jolt's `askPageToClose`).

/** The question on screen (CloseDialog.vue). */
export const closeQuestion = reactive({
  open: false,
  title: '',
  text: '',
  action: '',
  resolve: null as null | ((ok: boolean) => void),
});

export function answerCloseQuestion(ok: boolean): void {
  const resolve = closeQuestion.resolve;
  closeQuestion.open = false;
  closeQuestion.resolve = null;
  resolve?.(ok);
}

/** True when closing this window would lose a message. */
const holdsMessage = (): boolean => composeDirty() || (compose.open && compose.sending) || waitingDrafts() > 0;

/** What would be lost, as sentences; empty when nothing would. */
function losses(unsentElsewhere: number): string[] {
  const lines: string[] = [];
  if (compose.open && compose.sending) lines.push('A message is still being sent.');
  else if (composeDirty()) lines.push('The message you are writing is not sent and will be lost.');
  const waiting = waitingDrafts();
  if (waiting > 0) lines.push(waiting === 1 ? 'A message waiting to come back here will be lost.' : `${waiting} messages waiting to come back here will be lost.`);
  if (unsentElsewhere > 0) {
    lines.push(unsentElsewhere === 1
      ? 'A message in another window is not sent and will be lost.'
      : `Messages in ${unsentElsewhere} other windows are not sent and will be lost.`);
  }
  return lines;
}

/** A move that the server never answers must not keep the window open for ever. */
const MOVES_WAIT_MS = 15_000;

function movesFinished(): Promise<void> {
  if (moveState.pending === 0) return Promise.resolve();
  showToast('Closing in a moment', 'Mail is still being moved on the server.');
  return new Promise((resolve) => {
    const done = (): void => {
      clearTimeout(timer);
      stop();
      resolve();
    };
    const timer = setTimeout(done, MOVES_WAIT_MS);
    const stop = watch(() => moveState.pending, (pending) => pending === 0 && done());
  });
}

/** Whether the window may close. */
async function mayClose(request: CloseRequest): Promise<boolean> {
  // Other windows close with the main one only.
  const elsewhere = popout || composeToken ? 0 : await api.unsentElsewhere().then((r) => r.count).catch(() => 0);
  const lines = losses(elsewhere);
  if (lines.length > 0) {
    request.bringToFront();
    const confirmed = await new Promise<boolean>((resolve) => {
      Object.assign(closeQuestion, {
        open: true,
        title: popout ? 'Close this window?' : 'Quit Parsel?',
        text: lines.join('\n'),
        action: popout ? 'Close' : 'Quit',
        resolve,
      });
    });
    if (!confirmed) return false;
  }
  await movesFinished();
  return true;
}

/** Starts answering close questions; a window other than the main one also tells Java whether it holds an unsent message. */
export function initClosing(): void {
  onCloseRequest(mayClose);
  if (popout || composeToken) {
    watch(holdsMessage, (unsent) => api.setUnsent(unsent).catch(() => {}));
  }
}
