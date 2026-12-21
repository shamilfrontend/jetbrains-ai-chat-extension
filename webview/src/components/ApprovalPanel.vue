<script setup lang="ts">
import { state, respondToApproval, openApprovalDiff } from '../stores/chat'
import DiffView from './DiffView.vue'
</script>

<template>
  <div v-if="state.approvals.length" class="approvals">
    <div v-for="approval in state.approvals" :key="approval.toolCallId" class="approval-card">
      <div class="approval-head">
        <span class="approval-icon">!</span>
        <div class="approval-head-text">
          <div class="approval-title">{{ approval.title }}</div>
          <div class="approval-sub">
            {{ approval.toolName || approval.toolCallId }}
            <template v-if="approval.serverLabel"> · {{ approval.serverLabel }}</template>
          </div>
        </div>
      </div>
      <div class="approval-body">
        <DiffView :diff="approval.diff" :command="approval.command" />
      </div>
      <div class="approval-actions">
        <button class="btn btn-primary" type="button" @click="respondToApproval(approval.toolCallId, 'approve')">
          Approve
        </button>
        <button class="btn" type="button" @click="respondToApproval(approval.toolCallId, 'reject')">
          Reject
        </button>
        <button
          v-if="approval.diff"
          class="btn btn-ghost"
          type="button"
          @click="openApprovalDiff(approval.toolCallId)"
        >
          Открыть diff в IDE
        </button>
        <button
          v-if="approval.allowAlways !== false"
          class="btn btn-ghost"
          type="button"
          @click="respondToApproval(approval.toolCallId, 'always')"
        >
          Always allow in session
        </button>
      </div>
    </div>
  </div>
</template>
