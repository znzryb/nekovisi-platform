<script setup lang="ts">
// 抽奖 /lottery：完全对齐主站亮/暗设计系统 + 60fps 精密机械老虎机 + 抽完礼花特效 + 持久化记录
// 键盘：空格 / Enter 开始抽奖、F 全屏、Esc 返回首页。
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowLeft, Dices, History, Maximize2, Minimize2, Presentation } from 'lucide-vue-next'
import { useRouter } from 'vue-router'

import ConfettiBurst from '@/components/lottery/ConfettiBurst.vue'
import CountSelector from '@/components/lottery/CountSelector.vue'
import LotterySettingsPanel from '@/components/lottery/LotterySettingsPanel.vue'
import ResultPanel from '@/components/lottery/ResultPanel.vue'
import SlotMachine from '@/components/lottery/SlotMachine.vue'
import { useLottery } from '@/composables/useLottery'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'

const router = useRouter()
const lottery = useLottery()
const confettiRef = ref<InstanceType<typeof ConfettiBurst> | null>(null)
const demoMode = ref(false)
const showHistory = ref(true)
const isFullscreen = ref(false)
let resetTimer: ReturnType<typeof setTimeout> | null = null

const poolPercent = computed(() => {
  const total = lottery.state.names.length
  if (total === 0) return 0
  return Math.round((lottery.availableNames.value.length / total) * 100)
})

const latestRoundNumber = computed(() =>
  lottery.state.results.length > 0 ? lottery.state.results[lottery.state.results.length - 1].round : undefined,
)

// 本轮抽取落定：放礼花，1.5s 后恢复可继续下一轮
watch(
  () => lottery.state.status,
  (status, prevStatus) => {
    if (resetTimer) clearTimeout(resetTimer)
    if (status === 'complete' && prevStatus === 'rolling') {
      confettiRef.value?.fire()
    }
    if (status === 'complete') {
      resetTimer = setTimeout(() => lottery.resetStatus(), 1500)
    }
  },
)

function toggleFullscreen() {
  if (typeof document === 'undefined') return
  if (!document.fullscreenElement) {
    void document.documentElement.requestFullscreen?.().catch(() => {})
  } else {
    void document.exitFullscreen?.().catch(() => {})
  }
}

function onFullscreenChange() {
  isFullscreen.value = Boolean(document.fullscreenElement)
}

function handleKeydown(e: KeyboardEvent) {
  const tag = (e.target as HTMLElement)?.tagName
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return
  if (e.key === ' ' || e.key === 'Enter') {
    e.preventDefault()
    if (lottery.canDraw.value && lottery.state.status !== 'rolling') {
      lottery.startDraw()
    }
  } else if (e.key === 'f' || e.key === 'F') {
    toggleFullscreen()
  } else if (e.key === 'Escape') {
    void router.push('/')
  }
}

onMounted(() => {
  window.addEventListener('keydown', handleKeydown)
  document.addEventListener('fullscreenchange', onFullscreenChange)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeydown)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  if (resetTimer) clearTimeout(resetTimer)
})
</script>

<template>
  <div class="flex h-screen w-screen overflow-hidden bg-background text-foreground">
    <!-- 礼花 Canvas 叠层 -->
    <ConfettiBurst ref="confettiRef" />

    <!-- 左栏：设置面板（与主站 Sidebar 同源语义令牌，演示模式收起） -->
    <aside
      class="flex w-80 shrink-0 flex-col border-r border-border bg-sidebar transition-all duration-200"
      :class="cn(demoMode && 'w-0 overflow-hidden border-r-0 opacity-0')"
    >
      <div class="flex h-14 shrink-0 items-center gap-2.5 border-b border-border px-4">
        <Button variant="ghost" size="icon" class="size-8" aria-label="返回主页" @click="router.push('/')">
          <ArrowLeft class="size-4" />
        </Button>
        <Dices class="size-4 text-primary" />
        <span class="text-sm font-semibold text-foreground">抽奖</span>
      </div>

      <div class="flex-1 overflow-y-auto p-4">
        <LotterySettingsPanel
          :source="lottery.state.source"
          :contest-id="lottery.state.contestId"
          :contest-load-mode="lottery.state.contestLoadMode"
          :name-field="lottery.state.nameField"
          :exclude-starred="lottery.state.excludeStarred"
          :selected-group="lottery.state.selectedGroup"
          :manual-text="lottery.state.manualText"
          :prize-label="lottery.state.prizeLabel"
          :allow-repeat="lottery.state.allowRepeat"
          :disabled="lottery.state.status === 'rolling'"
          @update:source="lottery.setSource"
          @update:contest-id="lottery.setContestId"
          @update:contest-load-mode="lottery.setContestLoadMode"
          @update:name-field="lottery.setNameField"
          @update:exclude-starred="lottery.setExcludeStarred"
          @update:selected-group="lottery.setSelectedGroup"
          @update:manual-text="lottery.setManualText"
          @update:prize-label="lottery.setPrizeLabel"
          @update:allow-repeat="lottery.setAllowRepeat"
          @update:names="lottery.setNames"
        />
      </div>

      <!-- 奖池计数底栏 -->
      <div class="shrink-0 space-y-2 border-t border-border bg-muted/40 px-4 py-3 text-sm text-muted-foreground">
        <template v-if="lottery.state.names.length > 0">
          <div class="flex items-center justify-between">
            <span>
              可抽 <strong class="font-mono text-foreground">{{ lottery.availableNames.value.length }}</strong> 人
            </span>
            <span class="text-xs">共 {{ lottery.state.names.length }} 人</span>
          </div>
          <div class="h-1.5 overflow-hidden rounded-xs bg-border">
            <div
              class="h-full bg-primary transition-all duration-300"
              :style="{ width: `${poolPercent}%` }"
            />
          </div>
        </template>
        <span v-else class="text-xs">未加载名单</span>
      </div>
    </aside>

    <!-- 中间主舞台 -->
    <div class="flex min-w-0 flex-1 flex-col">
      <!-- 顶部工具栏 -->
      <header class="flex h-14 shrink-0 items-center justify-between gap-3 border-b border-border bg-card px-5">
        <div class="flex items-center gap-2.5 text-xs">
          <Button v-if="demoMode" variant="ghost" size="sm" class="h-8 gap-1.5" @click="router.push('/')">
            <ArrowLeft class="size-3.5" />
            返回
          </Button>
          <template v-if="lottery.state.names.length > 0">
            <span class="rounded-sm border border-border bg-muted/60 px-2.5 py-1 font-mono font-medium text-foreground">
              剩余 {{ lottery.availableNames.value.length }} / {{ lottery.state.names.length }}
            </span>
            <span v-if="lottery.state.results.length > 0" class="hidden text-muted-foreground sm:inline">
              已抽取 {{ lottery.state.results.length }} 轮
            </span>
          </template>
        </div>

        <div class="flex items-center gap-2">
          <Button
            v-if="!demoMode"
            variant="outline"
            size="sm"
            class="h-8 gap-1.5 text-xs"
            @click="showHistory = !showHistory"
          >
            <History class="size-3.5" />
            中奖记录
            <span
              v-if="lottery.state.results.length > 0"
              class="rounded-sm bg-primary-muted px-1.5 text-[11px] font-semibold tabular-nums text-primary"
            >
              {{ lottery.state.results.length }}
            </span>
          </Button>

          <Button variant="outline" size="sm" class="h-8 gap-1.5 text-xs" @click="demoMode = !demoMode">
            <Presentation class="size-3.5" />
            {{ demoMode ? '退出演示模式' : '演示模式' }}
          </Button>

          <Button
            variant="outline"
            size="icon"
            class="size-8"
            :aria-label="isFullscreen ? '退出全屏' : '全屏显示'"
            :title="isFullscreen ? '退出全屏 (F)' : '全屏显示 (F)'"
            @click="toggleFullscreen"
          >
            <Minimize2 v-if="isFullscreen" class="size-3.5" />
            <Maximize2 v-else class="size-3.5" />
          </Button>
        </div>
      </header>

      <!-- 主画布（细微工程点阵背景，无光晕，亮暗自动适配） -->
      <main class="lottery-canvas flex min-h-0 flex-1 items-center justify-center overflow-auto px-6 py-6 sm:px-10">
        <SlotMachine
          :names="lottery.availableNames.value"
          :all-names="lottery.state.names"
          :winners="lottery.state.currentWinners"
          :status="lottery.state.status"
          :prize-label="lottery.state.prizeLabel"
          :round-number="latestRoundNumber"
          @complete="lottery.completeDraw"
        />
      </main>

      <!-- 底部操控栏 -->
      <footer class="shrink-0 border-t border-border bg-card px-6 py-4 sm:px-8">
        <div class="mx-auto flex max-w-5xl flex-wrap items-center justify-between gap-4">
          <CountSelector
            :value="lottery.state.drawCount"
            :max="Math.max(lottery.availableNames.value.length, 1)"
            @update:value="lottery.setDrawCount"
          />

          <Button
            size="lg"
            class="h-11 min-w-[180px] gap-2 rounded-md px-8 text-sm font-semibold shadow-sm"
            :disabled="!lottery.canDraw.value || lottery.state.status === 'rolling'"
            aria-label="开始抽奖"
            @click="lottery.startDraw()"
          >
            <Dices class="size-4" :class="lottery.state.status === 'rolling' && 'animate-spin'" />
            <span>{{ lottery.state.status === 'rolling' ? '抽取中...' : '开始抽奖' }}</span>
            <kbd class="hidden rounded-xs bg-primary-foreground/20 px-1.5 py-0.5 font-mono text-[10px] font-medium sm:inline">
              Space
            </kbd>
          </Button>

          <div class="min-w-[140px] text-right text-xs">
            <p v-if="lottery.isExhausted.value" class="font-medium text-warning">全部抽完</p>
            <p v-else-if="lottery.state.names.length > 0" class="text-muted-foreground">
              按 <kbd class="rounded-xs border border-border bg-muted px-1.5 py-0.5 font-mono text-[10px] text-foreground">Space</kbd> 抽取
            </p>
          </div>
        </div>
      </footer>
    </div>

    <!-- 右栏：持久化中奖记录抽屉 -->
    <aside
      v-if="!demoMode && showHistory"
      class="fixed bottom-0 right-0 top-14 z-30 w-80 shrink-0 border-l border-border bg-card shadow-lg lg:static lg:z-auto lg:shadow-none"
    >
      <ResultPanel
        :results="lottery.state.results"
        :disabled="lottery.state.status === 'rolling'"
        @undo="lottery.undoLastRound"
        @clear="lottery.clearResults"
      />
    </aside>
  </div>
</template>

<style scoped>
.lottery-canvas {
  background-image: radial-gradient(
    color-mix(in oklch, var(--color-foreground) 9%, transparent) 1px,
    transparent 1px
  );
  background-size: 24px 24px;
}
</style>
