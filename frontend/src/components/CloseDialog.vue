<script setup lang="ts">
import { DialogContent, DialogDescription, DialogOverlay, DialogPortal, DialogRoot, DialogTitle } from 'reka-ui';
import { answerCloseQuestion, closeQuestion } from '../closing';
</script>

<template>
  <DialogRoot :open="closeQuestion.open" @update:open="(open: boolean) => !open && answerCloseQuestion(false)">
    <DialogPortal>
      <DialogOverlay class="close-overlay" />
      <DialogContent class="close-dialog">
        <DialogTitle class="title">{{ closeQuestion.title }}</DialogTitle>
        <DialogDescription class="text">{{ closeQuestion.text }}</DialogDescription>
        <div class="actions">
          <button class="btn" type="button" @click="answerCloseQuestion(false)">Cancel</button>
          <button class="btn quit" type="button" @click="answerCloseQuestion(true)">{{ closeQuestion.action }}</button>
        </div>
      </DialogContent>
    </DialogPortal>
  </DialogRoot>
</template>

<style>
/* Rendered in a portal, so not scoped. Above everything else: closing can be asked for at any moment. */
.close-overlay {
  position: fixed;
  inset: 0;
  z-index: 70;
  background: rgba(0, 0, 0, 0.4);
}
.close-dialog {
  position: fixed;
  z-index: 71;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: 400px;
  max-width: calc(100vw - 32px);
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 16px;
  background: var(--bg-raised);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-lg);
  box-shadow: 0 12px 40px rgba(0, 0, 0, 0.28);
  color: var(--text);
}
.close-dialog .title {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
}
.close-dialog .text {
  margin: 0;
  color: var(--text-2);
  white-space: pre-line;
}
.close-dialog .actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 6px;
}
.close-dialog .btn.quit {
  border-color: var(--danger);
  color: var(--danger);
  font-weight: 600;
}
</style>
