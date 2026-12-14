import React, { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import claudeIcon from '../../src/main/resources/icons/claude.svg?inline'
import Markdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import hljs from 'highlight.js/lib/common'
import './styles.css'

type Kind = 'FEED' | 'SEARCH' | 'SAVED'
type Mode = 'search' | 'filter' | 'find'
type Depth = 'QUICK' | 'STANDARD' | 'DEEP'
type Anchor = { key: string; offset: number; folds: string[]; media?: boolean | null }
type Card = { visited?: boolean; saved?: boolean; id: string; title: string; author: string; cover: boolean; summary: string | null; liked?: string; comments?: string; collected?: string }
type Comment = { key: string; author: string; content: string; liked?: string; replyCount?: number; replyTo?: string; replies: Comment[]; moreReplies?: boolean; pictures?: number }
type Note = { title: string; author: string; body: string; liked?: string; images: number; comments: Comment[]; loaded: number; total?: string; moreComments: boolean }
type History = { id: number; kind: Kind; query: string; time: number; count: number; visited: number }
type Platform = { id: string; title: string; enabled: boolean; moreComments: boolean }
type State = {
  version: number; revision: number; session: number; kind: Kind; query: string; filter: string
  platforms: Platform[]; platform: string; connection: string; depth: Depth; layout: string
  dark: boolean; scale: number; autoImages: boolean; markdown: boolean; imageRevision: number
  cards: Card[]; reading: boolean; selected: string | null; position: number; visited: number
  note: Note | null; saved: boolean; showComments: boolean
  listStatus: string; listFailed: boolean; listRequest: number | null
  noteStatus: string; noteFailed: boolean; noteRequest: number | null
  commentsStatus: string; commentsRequest: number | null; repliesKey: string | null; repliesStatus: string
  summary: string | null; continueSummaries: boolean; history: History[]
  listAnchor: Anchor; noteAnchor: Anchor
  disguise: boolean
}
// 老板键画面用到的项目代码，来自 IDE 已打开的文件，start 是 lines 第一行的行号。
type Source = { file: string; start: number; lines: string[] }
type Work = { file: string; line: number; sources: Source[] }
type ClaudeItem = { files?: { path: string; diff: string }[]; attachments?: number; id: string; kind: 'user' | 'text' | 'tool'; text: string; name: string; target: string; running: boolean; error: boolean }
type ClaudeAsk = { files?: { path: string; diff: string }[]; id: string; tool: string; detail: string; questions: { question: string; multi: boolean; options: { label: string; description: string }[] }[] }
type ClaudeModel = { value: string; name: string; description: string; efforts: string[] }
type ClaudeSession = { id: string; title: string; time: number; status: string }
type ClaudeBase = {
  context?: string; accepted?: string; sending?: boolean
  session: string; title: string; busy: boolean; since: number; outcome: string; notice: string; live: string
  model: string; effort: string; mode: string; jump: boolean; ask: ClaudeAsk | null
}
type ClaudeLists = { models: ClaudeModel[]; commands: { name: string; description: string }[]; sessions: ClaudeSession[]; files: string[] }
// 插件发来的增量，列表为 null 表示沿用上次的
type ClaudeUpdate = ClaudeBase & { [Key in keyof ClaudeLists]: ClaudeLists[Key] | null } &
  { reset: boolean; total: number; changes: { index: number; item: ClaudeItem }[] }
type ClaudeState = ClaudeBase & ClaudeLists & { items: ClaudeItem[] }
type ImageEvent = { session: number; note: string | null; key: string; data: string | null; revision: number }
type Action = { images?: string[]; type: string; session?: number; note?: string | null; value?: string; keys?: string[]; number?: number; anchor?: Anchor }
type ActionInput = Omit<Action, 'type'>
type Send = (type: string, input?: ActionInput) => void
type Command = { name: string; description: string; parameter?: 'search' | 'filter' | 'find'; note?: boolean }
type Matches = { index: number; total: number }

declare global {
  interface Window {
    codefishAttach: (dispatch: (raw: string) => void, token: string) => void
    codefishState: (state: State) => void
    codefishImage: (image: ImageEvent) => void
    codefishVisible: () => void
    codefishWork: (work: Work | null) => void
    codefishCover: () => void
    codefishCodex: (update: CodexUpdate) => void
    codefishClaude: (update: ClaudeUpdate) => void
  }
}

const blankAnchor: Anchor = { key: '', offset: 0, folds: [] }
const emptyState: State = {
  version: 1, revision: 0, session: 0, kind: 'FEED', query: '', filter: '',
  platforms: [], platform: '', connection: 'UNKNOWN', depth: 'STANDARD', layout: 'COMPACT',
  dark: matchMedia('(prefers-color-scheme: dark)').matches, scale: 1, autoImages: true, markdown: false, imageRevision: 0,
  cards: [], reading: false, selected: null, position: 0, visited: 0, note: null, saved: false, showComments: true,
  listStatus: '正在打开阅读器…', listFailed: false, listRequest: 0,
  noteStatus: '', noteFailed: false, noteRequest: null, commentsStatus: '', commentsRequest: null, repliesKey: null, repliesStatus: '',
  summary: null, continueSummaries: false, history: [], listAnchor: blankAnchor, noteAnchor: blankAnchor, disguise: true,
}
const connectionNames: Record<string, string> = {
  UNKNOWN: '待连接', CHECKING: '检查登录', CONNECTED: '已连接', LOGIN_REQUIRED: '需要登录', UNAVAILABLE: '连接异常',
  SERVICE_ERROR: '服务暂不可用',
}
const modes: Record<Mode, string> = { search: '搜索笔记', filter: '筛选列表', find: '笔记内查找' }
const layouts = { COMPACT: '单页', VERTICAL: '上下分栏', WIDE: '宽屏分栏' }
const depths = { QUICK: '快速', STANDARD: '标准', DEEP: '深入' }
const commands: Command[] = [
  { name: 'feed', description: '返回推荐' }, { name: 'home', description: '返回推荐' },
  { name: 'search', description: '搜索小红书', parameter: 'search' },
  { name: 'filter', description: '筛选已加载列表', parameter: 'filter' },
  { name: 'find', description: '查找正文与已加载评论', parameter: 'find', note: true },
  { name: 'next', description: '下一篇', note: true }, { name: 'prev', description: '上一篇', note: true },
  { name: 'refresh', description: '刷新当前列表' }, { name: 'comments', description: '展开或收起评论', note: true },
  { name: 'images', description: '展开或收起附件', note: true }, { name: 'save', description: '切换本地收藏', note: true },
  { name: 'history', description: '打开浏览历史' }, { name: 'settings', description: '打开插件设置' },
  { name: 'clear', description: '清空当前阅读视图' },
]

let transport: ((raw: string) => void) | null = null
let page = ''
let actionId = 0
let readyAt = 0
let openedAt = 0
let lastState = emptyState
const stateListeners = new Set<(state: State) => void>()
// 封面只通知订阅这篇笔记的组件，避免每张图都触发整个应用和评论树重绘。
const covers = new Map<string, string>()
const coverListenersById = new Map<string, Set<() => void>>()
const imageListeners = new Set<(image: ImageEvent) => void>()
const visibleListeners = new Set<() => void>()
const coverListeners = new Set<() => void>()
let lastWork: Work | null = null
const workListeners = new Set<(work: Work | null) => void>()

// 计算点击到正文首帧、页面就绪到列表首帧的耗时，避免把网络耗时当作显示耗时。
function reportFrame(value: 'list' | 'preview' | 'note', session: number, start: number, note?: string | null) {
  requestAnimationFrame(() => requestAnimationFrame(() => {
    if (lastState.session !== session || (note && lastState.selected !== note)) return
    send({ type: 'painted', session, note, value, number: Math.round(performance.now() - start) })
  }))
}

function send(action: Action) {
  if (['open', 'next', 'previous', 'retryNote'].includes(action.type)) openedAt = performance.now()
  if (['back', 'home', 'search', 'saved', 'restore', 'clearView'].includes(action.type)) openedAt = 0
  transport?.(JSON.stringify({ version: 1, page, id: ++actionId, ...action }))
}

window.codefishAttach = (dispatch: (raw: string) => void, token: string) => {
  transport = dispatch
  page = token
  actionId = 0
  readyAt = performance.now()
  send({ type: 'ready' })
}
window.codefishState = (state: State) => {
  if (state.version !== 1 || state.revision <= lastState.revision) return
  if (state.session !== lastState.session || state.imageRevision !== lastState.imageRevision) covers.clear()
  lastState = state
  stateListeners.forEach(listener => listener(state))
}
window.codefishImage = (image: ImageEvent) => {
  if (image.note !== null) return imageListeners.forEach(listener => listener(image))
  if (image.session !== lastState.session || image.revision !== lastState.imageRevision) return
  if (image.data) covers.set(image.key, image.data)
  else covers.delete(image.key)
  coverListenersById.get(image.key)?.forEach(listener => listener())
}
window.codefishVisible = () => visibleListeners.forEach(listener => listener())
window.codefishWork = (work: Work | null) => {
  lastWork = work
  workListeners.forEach(listener => listener(work))
}
let lastClaude: ClaudeState = {
  items: [], session: '', title: '', busy: false, since: 0, outcome: '', notice: '', live: '',
  model: '', effort: '', mode: '', jump: true, ask: null, models: [], commands: [], sessions: [], files: [],
}
const claudeListeners = new Set<(state: ClaudeState) => void>()
window.codefishClaude = ({ reset, total, changes, models, commands, sessions, files, ...base }: ClaudeUpdate) => {
  const items = reset ? [] : lastClaude.items.slice(0, total)
  changes.forEach(change => { items[change.index] = change.item })
  lastClaude = { ...base, items, models: models ?? lastClaude.models, commands: commands ?? lastClaude.commands,
    sessions: sessions ?? lastClaude.sessions, files: files ?? lastClaude.files }
  claudeListeners.forEach(listener => listener(lastClaude))
}
window.codefishCover = () => coverListeners.forEach(listener => listener())

// 伪装时的命令说明，去掉平台和内容相关的字眼。
const quietCommands: Record<string, string> = {
  feed: 'Back to sessions', home: 'Back to sessions', search: 'Search sessions', filter: 'Filter sessions',
  find: 'Find in conversation', next: 'Next session', prev: 'Previous session', refresh: 'Refresh sessions',
  comments: 'Toggle task output', images: 'Toggle attachments', save: 'Star this session',
  history: 'Open history', settings: 'Open settings', clear: 'Clear conversation',
}
const quietDepths: Record<Depth, string> = { QUICK: 'Low', STANDARD: 'Medium', DEEP: 'High' }
const quietModes: Record<Mode, string> = { search: 'Edit automatically', filter: 'Filter sessions', find: 'Find in conversation' }
const quietPlaceholders: Record<Mode, string> = { search: 'Ask Claude to edit…', filter: 'Filter sessions…', find: 'Find in conversation…' }

const iconPaths: Record<string, string> = {
  new: 'M8 3H3.8A1.8 1.8 0 0 0 2 4.8v7.4A1.8 1.8 0 0 0 3.8 14h7.4a1.8 1.8 0 0 0 1.8-1.8V8M7 9l.6-2.3L12.3 2a1.2 1.2 0 0 1 1.7 1.7L9.3 8.4Z',
  down: 'M4 6l4 4 4-4', copy: 'M6 6h7v8H6zM10 3V2H3v8h1', queue: 'M3 4h8M3 8h6M3 12h4M10 12l3-3m0 0v4m0-4H9',
  local: 'M2 3h12v8H2zM6 14h4M8 11v3', shield: 'M8 1.5 2.8 4v3.4Q3 12 8 14.5q5-2.5 5.2-7.1V4Z',
  back: 'M10 3.5 5.5 8l4.5 4.5', history: 'M2.8 8a5.2 5.2 0 1 0 1.6-3.8M2.6 2.6v2.6h2.6M8 5.2V8l2 1.4',
  refresh: 'M13.2 8a5.2 5.2 0 1 1-1.6-3.8M13.4 2.6v2.6h-2.6', more: 'M3.5 8h.01M8 8h.01M12.5 8h.01',
  bookmark: 'M4 2.5h8v11L8 11l-4 2.5z',
  slash: 'M2 2h12v12H2zM6 12l4-8',
  plus: 'M8 3v10M3 8h10', send: 'M8 12.8V3.4M4 7.2l4-4 4 4', stop: 'M4.5 4.5h7v7h-7z', code: 'M5.5 4.5 2 8l3.5 3.5M10.5 4.5 14 8l-3.5 3.5',
  prev: 'M9.5 4 5.5 8l4 4', next: 'M6.5 4l4 4-4 4', reader: 'M2 2.5h12v11H2zM5 2.5v11M8 6h3M8 9h2', file: 'M4 2.2h5l3 3v8.6H4zM9 2.2v3h3', image: 'M2.5 3.5h11v9h-11zM2.5 10.5l3-3 3 3 2-2 3 3',
}
/** 统一线宽的描边图标。 */
function Glyph({ name }: { name: string }) {
  return <svg className={`glyph glyph-${name}`} viewBox="0 0 16 16" aria-hidden="true"><path d={iconPaths[name]} /></svg>
}

/** 会转动的星芒，表示正在处理。 */
function Spark({ still = false }: { still?: boolean }) {
  return <img className={still ? 'spark still' : 'spark'} alt="" src={claudeIcon} draggable={false} />
}

type Screen = 'feed' | 'claude' | 'codex' | 'cover'
type Navigation = { nav: React.ReactNode }

/** 导航只订阅任务状态，不随每个流式文本片段重绘。 */
function subscribeClaude(listener: () => void) {
  claudeListeners.add(listener)
  return () => { claudeListeners.delete(listener) }
}

/** 三个入口始终在同一位置。工作演示是临时画面，不占用真实会话的入口。 */
function ViewNav({ screen, show, disguise }: { screen: Screen; show: (next: Screen) => void; disguise: boolean }) {
  const claude = React.useSyncExternalStore(subscribeClaude, () => lastClaude.ask ? 'ask' : lastClaude.busy ? 'busy' : lastClaude.outcome)
  const cx = React.useSyncExternalStore(subscribeCodex, () => codex.ask ? 'ask' : codex.busy || codex.externalRunning || codex.sending ? 'busy' : codex.outcome)
  const labels: Record<string, string> = { ask: 'Needs input', busy: 'Working', done: 'Done', failed: 'Failed' }
  /** 角标不改变按钮宽度，任务开始和结束时入口不会移动。 */
  const tab = (view: Screen, name: string, icon: React.ReactNode, status = '') => {
    const title = status ? name + ' · ' + labels[status] : name
    return <button type="button" title={title} aria-label={title} aria-pressed={view === screen}
      onClick={() => show(view)}>{icon}<span>{name}</span>{status && <i className={status} />}</button>
  }
  return <nav className="view-nav" aria-label="Switch view">
    {tab('feed', disguise ? 'Reader' : '小红书', <Glyph name="reader" />)}
    {tab('claude', 'Claude', <Spark still />, claude)}
    {tab('codex', 'Codex', <CodexMark />, cx)}
  </nav>
}

/** 从挂载或指定时刻开始计秒。 */
function useSeconds(from?: number) {
  const [seconds, setSeconds] = useState(() => from ? Math.floor((Date.now() - from) / 1000) : 0)
  useEffect(() => {
    const started = from ?? Date.now()
    const timer = window.setInterval(() => setSeconds(Math.floor((Date.now() - started) / 1000)), 1000)
    return () => window.clearInterval(timer)
  }, [from])
  return seconds
}

function Working({ label, from }: { label: string; from?: number }) {
  const seconds = useSeconds(from)
  return <div role="status" className="working"><Spark /><span>{label}…</span>{seconds > 0 && <small>{seconds}s</small>}</div>
}

/** 时间线上的一步。 */
function Step({ tone = 'done', children, spot }: { tone?: 'done' | 'quiet' | 'text' | 'busy' | 'failed'; children: React.ReactNode; spot?: string }) {
  return <div className={`step ${tone}`} data-spot={spot}>{children}</div>
}

/** 每条评论配一个固定的工具名，重新渲染时不变。 */
function toolName(key: string) {
  const names = ['Read', 'Grep', 'Bash', 'Read']
  return names[[...key].reduce((sum, char) => sum + char.charCodeAt(0), 0) % names.length]
}

/** 报错保留原因，只换掉会露馅的词。 */
function quietStatus(text: string) {
  return text.replace(/小红书/g, 'Claude').replace(/推荐笔记|笔记|推荐/g, '会话').replace(/评论|回复/g, '内容')
}

/** 帖子和评论里带平台名的字眼换成中性说法，话题标签去掉专用后缀。 */
function quietText(text: string) {
  return text.replace(/\[话题\]#/g, '').replace(/小红书|小红薯/g, '社区')
}

/** 系统默认昵称换成普通用户名。 */
function quietName(name: string) {
  const match = name.match(/^小红薯\s*(\w*)/)
  return match ? `user-${match[1].slice(0, 4).toLowerCase() || '0'}` : quietText(name)
}

function quietComment(comment: Comment): Comment {
  return { ...comment, author: quietName(comment.author), content: quietText(comment.content),
    replyTo: comment.replyTo && quietName(comment.replyTo), replies: comment.replies.map(quietComment) }
}

/** 伪装时统一处理要显示的文字，列表里没有表情图，代号直接去掉。 */
function quietState(state: State): State {
  if (!state.disguise) return state
  return { ...state,
    cards: state.cards.map(card => ({ ...card, author: quietName(card.author),
      summary: card.summary && quietText(card.summary).replace(/\[[^\[\]\s]{1,12}R\]/g, '').trim(),
      title: quietText(card.title).replace(/\[[^\[\]\s]{1,12}R\]/g, '').trim() })),
    note: state.note && { ...state.note, title: quietText(state.note.title), author: quietName(state.note.author),
      body: quietText(state.note.body), comments: state.note.comments.map(quietComment) } }
}

/** 缩略图点开后在面板里展开大图，不弹窗，切到工作画面时一起被盖住。 */
function Pictures({ count, source, full, label, open }: {
  count: number; source: (index: number) => string | null | undefined; full: (index: number) => string | null | undefined;
  label: string; open: (index: number) => void;
}) {
  const [shown, setShown] = useState<number | null>(null)
  const show = (index: number | null) => {
    setShown(index)
    if (index !== null && !full(index)) open(index)
  }
  useEffect(() => { send({ type: 'repaint' }) }, [shown])
  const large = shown === null ? null : full(shown)
  const small = shown === null ? null : source(shown)
  return <div className="pictures">
    <div className="thumbnails">{Array.from({ length: count }, (_, index) => {
      const picture = source(index)
      return <button type="button" key={index} aria-label={`${label}-${index + 1}.png`} aria-pressed={shown === index}
        onClick={() => show(shown === index ? null : index)}>
        {picture ? <img src={picture} alt="" draggable={false} /> : <Glyph name="image" />}</button>
    })}</div>
    {shown !== null && <div className="output large-picture">
      {large || small ? <button type="button" aria-label="Collapse" onClick={() => show(null)}><img src={(large || small)!} alt="" draggable={false} /></button>
        : <Glyph name="image" />}
      <div className="meta"><span>{label}-{shown + 1}.png{large === null ? ' · failed' : large ? '' : ' · reading…'}</span>
        {count > 1 && <span className="pager">
          <button type="button" aria-label="Previous image" disabled={shown === 0} onClick={() => show(shown - 1)}><Glyph name="prev" /></button>
          {shown + 1}/{count}
          <button type="button" aria-label="Next image" disabled={shown === count - 1} onClick={() => show(shown + 1)}><Glyph name="next" /></button></span>}
      </div></div>}
  </div>
}

function IconButton({ mark, label, onClick, disabled = false, className = '' }: {
  mark: string; label: string; onClick: () => void; disabled?: boolean; className?: string;
}) {
  return <button type="button" className={`icon ${className}`} title={label} aria-label={label}
    disabled={disabled} onClick={onClick}><span aria-hidden="true">{mark}</span></button>
}

function Menu({ label, title, className = '', children }: {
  label: React.ReactNode; title: string; className?: string; children: React.ReactNode;
}) {
  const details = useRef<HTMLDetailsElement>(null)
  const close = () => { if (details.current) details.current.open = false }
  useEffect(() => {
    const outside = (event: PointerEvent) => {
      if (!details.current?.contains(event.target as Node)) close()
    }
    document.addEventListener('pointerdown', outside)
    return () => document.removeEventListener('pointerdown', outside)
  }, [])
  return <details className={`menu ${className}`} ref={details} onKeyDown={event => {
    if (event.key === 'Escape' && details.current?.open) {
      event.stopPropagation()
      close()
      details.current.querySelector('summary')?.focus()
    }
  }}>
    <summary title={title} aria-label={title}>{label}</summary>
    <div className="menu-body" onClick={event => {
      if ((event.target as HTMLElement).closest('button:not(:disabled)')) {
        close()
        if (document.activeElement?.closest('details') === details.current) {
          details.current?.querySelector('summary')?.focus()
        }
      }
    }}>{children}</div>
  </details>
}

function MenuItem({ children, onClick, selected = false, disabled = false, title }: {
  children: React.ReactNode; onClick?: () => void; selected?: boolean; disabled?: boolean; title?: string;
}) {
  return <button type="button" className="menu-item" onClick={onClick} disabled={disabled} title={title}>
    <span aria-hidden="true" className="menu-check">{selected ? '✓' : ''}</span>{children}
  </button>
}

function LayoutItems({ layout, act }: { layout: string; act: Send }) {
  return Object.entries(layouts).map(([value, name]) => <MenuItem key={value} selected={layout === value}
    onClick={() => act('layout', { value })}>{name}</MenuItem>)
}

function kindLabel(kind: Kind, query: string) {
  if (kind === 'SEARCH') return query
  return kind === 'SAVED' ? '本地收藏' : '推荐'
}

/** 阅读和工作演示各有独立入口，点 Claude 始终进入真实会话。 */
function ClaudeHeader({ state, act, openHistory, cover, nav }: Navigation & { state: State; act: Send; openHistory: () => void; cover: () => void }) {
  const inNote = state.reading && state.layout === 'COMPACT'
  return <header className="masthead">
    {nav}
    <div className="brand">
      {inNote && <button type="button" className="icon" title="Back" aria-label="Back" onClick={() => act('back')}><Glyph name="back" /></button>}
      <span className="session-title"><span>{inNote ? state.note?.title || 'Reader' : 'Reader'}</span></span>
    </div>
    <div className="head-actions">
      <button type="button" className="icon" title="Show work (Esc)" aria-label="Work" onClick={cover}><Glyph name="code" /></button>
      <button type="button" className="icon" title="History" aria-label="History" onClick={openHistory}><Glyph name="history" /></button>
      <Menu label={<Glyph name="more" />} title="More" className="header-menu">
        <MenuItem onClick={() => act('home')}>Recent</MenuItem>
        <MenuItem onClick={() => act('saved')}>Starred</MenuItem>
        <div className="menu-label">Layout</div>
        {[['COMPACT', 'Single'], ['VERTICAL', 'Stacked'], ['WIDE', 'Side by side']].map(([value, name]) =>
          <MenuItem key={value} selected={state.layout === value} onClick={() => act('layout', { value })}>{name}</MenuItem>)}
        <div className="menu-label">Session</div>
        <MenuItem onClick={() => act('settings')}>Settings</MenuItem>
        <MenuItem onClick={() => act('clearCaches')}>Clear cache</MenuItem>
      </Menu>
    </div>
  </header>
}

function Header({ state, act, openHistory, nav }: Navigation & { state: State; act: Send; openHistory: () => void }) {
  const card = state.cards.find(item => item.id === state.selected)
  return <header className="masthead">
    {nav}
    <div className="brand">
      {state.reading && state.layout === 'COMPACT'
        ? <IconButton mark="‹" label="返回列表" onClick={() => act('back')} />
        : <button className="brand-symbol" title="打开推荐" aria-label="打开推荐" onClick={() => act('home')}>
          <span aria-hidden="true">≋</span></button>}
      <div className="brand-text"><span className="brand-name">CodeFish</span>
        {state.reading && state.layout === 'COMPACT' && card && <span className="header-title">{card.title}</span>}
      </div>
    </div>
    <div className="head-actions">
      <IconButton mark="↶" label="浏览历史" onClick={openHistory} />
      <Menu label="⋯" title="更多与设置" className="header-menu">
        <MenuItem onClick={() => act('home')}>推荐</MenuItem>
        <MenuItem onClick={() => act('saved')}>本地收藏</MenuItem>
        <div className="menu-label">阅读布局</div>
        <LayoutItems layout={state.layout} act={act} />
        <MenuItem onClick={() => act('settings')}>插件设置</MenuItem>
        <MenuItem onClick={() => act('clearCaches')}>清除缓存</MenuItem>
      </Menu>
    </div>
  </header>
}

function Skeleton({ note = false }) {
  const rows = note ? 2 : 4
  return <div className={note ? 'skeleton note-skeleton' : 'skeleton'} aria-hidden="true">
    {Array.from({ length: rows }, (_, index) => <div className="sk-row" key={index}>
      {!note && <span className="sk-cover" />}<div><span /><span /><span /></div>
    </div>)}
  </div>
}

/** 列表与详情首图共用同一条内存地址，切换会话时重新读取快照。 */
function useCover(id: string | null) {
  const subscribe = React.useCallback((listener: () => void) => {
    if (!id) return () => {}
    const listeners = coverListenersById.get(id) ?? new Set<() => void>()
    coverListenersById.set(id, listeners)
    listeners.add(listener)
    return () => {
      listeners.delete(listener)
      if (!listeners.size) coverListenersById.delete(id)
    }
  }, [id])
  return React.useSyncExternalStore(subscribe, () => id ? covers.get(id) : undefined)
}

/** 图片失败时保留原有留白，滚动和键盘焦点不随下载进度移动。 */
function CardCover({ id }: { id: string }) {
  const source = useCover(id)
  const [failed, setFailed] = useState<string>()
  return <span className="cover" aria-hidden="true">{source && source !== failed
    ? <img src={source} alt="" draggable={false} decoding="async" onError={() => setFailed(source)} />
    : <Glyph name="image" />}</span>
}

function useImages(state: State) {
  const [images, setImages] = useState<Record<string, string | null>>({})
  useLayoutEffect(() => {
    setImages({})
    // 同一帧内到达的图集、评论图和表情只触发一次阅读器渲染。
    let frame = 0
    const pending = new Map<string, string | null>()
    const listener = (image: ImageEvent) => {
      if (image.session !== state.session || image.revision !== state.imageRevision) return
      if (image.note !== lastState.selected) return
      pending.set(`note:${image.note}:${image.key}`, image.data)
      if (frame) return
      frame = requestAnimationFrame(() => {
        frame = 0
        const batch = [...pending]
        pending.clear()
        setImages(previous => {
          if (batch.every(([key, data]) => previous[key] === data)) return previous
          const entries = new Map(Object.entries(previous))
          for (const [key, data] of batch) {
            entries.delete(key)
            entries.set(key, data)
          }
          const originals = [...entries.keys()].filter(key => key.includes(':full:'))
          for (const key of originals.slice(0, -6)) entries.delete(key)
          return Object.fromEntries([...entries].slice(-300))
        })
      })
    }
    imageListeners.add(listener)
    return () => { imageListeners.delete(listener); cancelAnimationFrame(frame) }
  }, [state.session, state.imageRevision])
  return images
}

function scrollAnchor(element: HTMLElement, folds: string[] = [], media?: boolean): Anchor {
  const top = element.getBoundingClientRect().top
  const first = [...element.querySelectorAll<HTMLElement>('[data-spot]')].find(child =>
    child.getBoundingClientRect().bottom > top)
  return {
    key: first?.dataset.spot || '',
    offset: Math.round(first ? top - first.getBoundingClientRect().top : element.scrollTop),
    folds, media,
  }
}

function restoreScroll(element: HTMLElement, anchor: Anchor) {
  const child = [...element.querySelectorAll<HTMLElement>('[data-spot]')].find(item => item.dataset.spot === anchor.key)
  element.scrollTop = child
    ? Math.max(0, element.scrollTop + child.getBoundingClientRect().top - element.getBoundingClientRect().top + anchor.offset)
    : Math.max(0, anchor.offset)
}

function useScrollSave(save: () => void) {
  const timer = useRef(0)
  useEffect(() => () => window.clearTimeout(timer.current), [])
  return () => {
    window.clearTimeout(timer.current)
    timer.current = window.setTimeout(save, 140)
  }
}

function Explore({ state, act, visible, flush }: {
  state: State; act: Send; visible: boolean; flush: React.MutableRefObject<() => void>
}) {
  const panel = useRef<HTMLElement>(null)
  const selectedFocus = useRef(false)
  useLayoutEffect(() => {
    if (visible && state.cards.length && readyAt && state.kind === 'FEED') {
      reportFrame('list', state.session, readyAt)
      readyAt = 0
    }
  }, [visible, state.cards.length, state.session, state.kind])
  // 停留才预取；滚动、离开卡片或切走列表时撤销未发出的任务。
  const hoverTimer = useRef<number | undefined>(undefined)
  const stopHover = () => window.clearTimeout(hoverTimer.current)
  useEffect(() => stopHover, [state.session, visible, state.filter])
  function warmCard(id: string) {
    stopHover()
    const dwellMs = 400
    hoverTimer.current = window.setTimeout(() => act('warmCard', { note: id }), dwellMs)
  }
  const save = () => {
    if (visible && panel.current) send({ type: 'anchor', session: state.session, anchor: scrollAnchor(panel.current) })
  }
  flush.current = save
  const saveList = useScrollSave(save)
  const onScroll = () => { stopHover(); saveList() }
  const cardIds = state.cards.map(card => card.id).join(',') // 摘要更新时保留相同的可见性订阅。
  useLayoutEffect(() => {
    if (!visible || !panel.current) {
      send({ type: 'visible', session: state.session, keys: [] })
      return
    }
    restoreScroll(panel.current, state.listAnchor)
    if (selectedFocus.current) {
      const card = [...panel.current.querySelectorAll<HTMLElement>('[data-card]')].find(row => row.dataset.card === state.selected)
      card?.focus({ preventScroll: true })
      selectedFocus.current = false
    }
  }, [state.session, visible, state.filter, state.layout])
  useEffect(() => {
    if (!visible || !panel.current) return
    const root = panel.current
    const rows = [...root.querySelectorAll<HTMLElement>('[data-card]')]
    const intersects = new Set<string>()
    const publish = () => send({ type: 'visible', session: state.session, keys: [...intersects].slice(0, 24) })
    const observer = new IntersectionObserver(entries => {
      for (const entry of entries) {
        const key = (entry.target as HTMLElement).dataset.card!
        if (entry.isIntersecting) intersects.add(key)
        else intersects.delete(key)
      }
      publish()
    // 向上下各多看一行，只提前准备封面。正文仍需悬停或空闲预算。
    }, { root, rootMargin: '100px 0px' })
    rows.forEach(row => observer.observe(row))
    visibleListeners.add(publish)
    if (!rows.length) publish()
    return () => { observer.disconnect(); visibleListeners.delete(publish) }
  }, [state.session, visible, cardIds, state.imageRevision, state.autoImages])

  // 两种外观共用一列阅读列表，保留键盘导航、滚动锚点和各自的提示文案。
  const cards = <div className="cards">{state.cards.map(card => {
    const saveLabel = state.disguise ? card.saved ? 'Unstar' : 'Star' : card.saved ? '取消收藏' : '收藏'
    const counts = state.disguise ? card.liked : [card.liked && `${card.liked} 赞`, card.comments && `${card.comments} 评论`,
      card.collected && `${card.collected} 收藏`].filter(Boolean).join(' · ')
    const summary = card.summary?.trim()
    return <div className="card-row" key={card.id} data-spot={card.id} data-read={card.visited || undefined}>
      <button type="button" className="card" data-card={card.id} aria-current={state.selected === card.id || undefined}
        onMouseEnter={() => warmCard(card.id)} onMouseLeave={stopHover}
        onFocus={event => { if (event.currentTarget.matches(':focus-visible')) warmCard(card.id) }} onBlur={stopHover}
        onClick={() => { stopHover(); selectedFocus.current = true; act('open', { note: card.id }) }}>
        <span className="card-copy">
          <strong>{card.title || (state.disguise ? 'Untitled' : '无标题')}</strong>
          {summary && summary !== card.title && <span className="summary">{summary}</span>}
          <span className="byline"><span>{card.author}</span>{counts && <span>{counts}</span>}</span>
        </span>
        {state.autoImages && card.cover && <CardCover id={card.id} />}
      </button>
      <button type="button" className="card-save" aria-pressed={!!card.saved} title={saveLabel} aria-label={saveLabel}
        onClick={() => { stopHover(); act('saveCard', { note: card.id }) }}><Glyph name="bookmark" /></button>
    </div>
  })}</div>

  if (state.disguise) return <section ref={panel} className="scroll explore" hidden={!visible} onScroll={onScroll} tabIndex={0} aria-label="Sessions">
    <div className="list-head"><span>{state.kind === 'SEARCH' ? `Results for “${state.query}”` : state.kind === 'SAVED' ? 'Starred' : 'Recent'}</span>
      {state.filter && <button type="button" className="chip" aria-label="Clear filter" onClick={() => act('filter', { value: '' })}>{state.filter} ×</button>}
      {state.listRequest !== null && <Working label="Thinking" />}
      {state.kind !== 'SAVED' && <button type="button" className="icon" title="Refresh" aria-label="Refresh"
        disabled={state.listRequest !== null} onClick={() => act('refresh')}><Glyph name="refresh" /></button>}
    </div>
    {state.listFailed && <div className="notice" role="status">{quietStatus(state.listStatus)}
      <button type="button" className="text-button" onClick={() => act('refresh')}>Retry</button></div>}
    {!state.cards.length && state.listRequest === null && !state.listFailed && <div className="empty">No sessions</div>}
    {!state.cards.length && state.listRequest !== null && <Skeleton />}
    {cards}
  </section>

  const title = state.kind === 'FEED' ? '发现' : state.kind === 'SEARCH' ? '搜索结果' : '本地收藏'
  const subtitle = state.kind === 'FEED' ? '为你推荐' : state.kind === 'SEARCH' ? '“' + state.query + '”' : '当前项目收藏的笔记'
  return <section ref={panel} className="scroll explore" hidden={!visible} onScroll={onScroll} tabIndex={0} aria-label={title}>
    <div className="section-head">
      <div><h1>{title}</h1><div className="subheading">{subtitle}</div></div>
      {state.kind !== 'SAVED' && <IconButton mark="↻" label="刷新当前列表" onClick={() => act('refresh')} disabled={state.listRequest !== null} />}
    </div>
    {state.filter && <div className="filter-chip">
      <span>筛选：{state.filter}</span><button type="button" onClick={() => act('filter', { value: '' })} aria-label="清除筛选">×</button>
    </div>}
    {state.listFailed && <div className="notice" role="status">{state.listStatus}
      <button type="button" className="text-button" onClick={() => act('refresh')}>重试</button></div>}
    {state.listRequest !== null && <div role="status" className="load-label"><span className="spinner" />{state.listStatus}</div>}
    <div className="feed-meta"><span>{state.cards.length} 篇笔记</span>
      {state.summary && <span role="status">正在补充摘要…</span>}
      {state.continueSummaries && <button type="button" className="text-button" onClick={() => act('continueSummaries')}>继续补充摘要</button>}
    </div>
    {!state.cards.length && state.listRequest !== null && <Skeleton />}
    {!state.cards.length && state.listRequest === null && !state.listFailed && <div className="empty">
      {state.filter ? '当前列表里没有匹配项' : state.kind === 'SEARCH' ? '没有找到相关笔记'
        : state.kind === 'SAVED' ? '还没有本地收藏' : '暂时没有推荐'}
    </div>}
    {cards}
  </section>
}

function highlighted(text: string, query: string) {
  if (!query) return text
  const safe = query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const parts = text.split(new RegExp('(' + safe + ')', 'giu'))
  return parts.map((part, index) => index % 2 ? <mark key={index}>{part}</mark> : part)
}

// 表情代号有图就换成图片，没有图或还在加载时保留原文。
function rich(text: string, query: string, picture: (name: string) => string | null | undefined) {
  return text.split(/(\[[^\[\]\s]{1,12}\])/).map((part, index) => {
    const source = index % 2 ? picture(part) : null
    if (source === '') return null
    return source ? <img key={index} className="emoji" src={source} alt={part} title={part} draggable={false} />
      : <React.Fragment key={index}>{highlighted(part, query)}</React.Fragment>
  })
}

function CommentPictures({ comment, images, note, act, inline = false }: {
  comment: Comment; images: Record<string, string | null>; note: string | null; act: Send; inline?: boolean
}) {
  if (!comment.pictures) return null
  if (inline) return <Pictures count={comment.pictures} label="attachment" source={index => images[`note:${note}:p:${comment.key}:${index}`]}
    full={index => images[`note:${note}:full:${comment.key}:${index}`]} open={index => act('commentPicture', { value: comment.key, number: index })} />
  return <div className="thumbnails">{Array.from({ length: comment.pictures }, (_, index) => {
    const picture = images[`note:${note}:p:${comment.key}:${index}`]
    return <button type="button" key={index} aria-label={`attachment ${index + 1}`}
      onClick={() => act('commentPicture', { value: comment.key, number: index })}>
      {picture ? <img src={picture} alt="" draggable={false} /> : <Glyph name="image" />}
    </button>
  })}</div>
}

function matchIn(comment: Comment, query: string) {
  return [comment.author, comment.content, comment.replyTo].some(value => value?.toLocaleLowerCase().includes(query.toLocaleLowerCase()))
}

function Reader({ state, act, visible, find, findStep, setMatches, toggleMedia, flush }: {
  state: State; act: Send; visible: boolean; find: string; findStep: number;
  setMatches: (value: Matches) => void;
  toggleMedia: React.MutableRefObject<() => void>; flush: React.MutableRefObject<() => void>;
}) {
  const panel = useRef<HTMLElement>(null)
  const [folds, setFolds] = useState<string[]>([])
  const [media, setMedia] = useState(false)
  const canRender = visible && !!state.note
  const shown = state.note
  const images = useImages(state)
  const cover = useCover(visible && state.autoImages ? state.selected : null)
  const card = state.cards.find(item => item.id === state.selected)
  // 预览只使用列表已有的内容，独立计时，不提前结束正文首帧统计。
  const preview = !shown && state.noteRequest !== null && card
  useLayoutEffect(() => {
    if (!visible || !state.reading || !preview || !openedAt) return
    if (panel.current) panel.current.scrollTop = 0
    reportFrame('preview', state.session, openedAt, state.selected)
  }, [visible, state.reading, state.session, state.selected, state.noteRequest])
  useLayoutEffect(() => {
    if (canRender && state.reading && openedAt) {
      reportFrame('note', state.session, openedAt, state.selected)
      openedAt = 0
    }
  }, [canRender, state.reading, state.session, state.selected])
  // 详情首图还在路上时沿用这篇的封面，实际缩略图返回后替换。
  function notePicture(index: number) {
    const picture = images[`note:${state.selected}:${index}`]
    return picture === undefined && index === 0 && state.autoImages ? cover : picture
  }
  const emoji = (name: string) => {
    const source = images[`note:${state.selected}:e:${name}`]
    // 伪装时没有图的表情代号直接不显示
    return source || (state.disguise && name.endsWith('R]') ? '' : source)
  }
  const identity = `${state.session}:${state.selected ?? ''}`
  const findIndex = useRef(-1)

  function save(nextFolds = folds, nextMedia = media) {
    if (canRender && panel.current) send({ type: 'anchor', session: state.session, note: state.selected,
      anchor: scrollAnchor(panel.current, nextFolds, nextMedia) })
  }
  flush.current = () => save()
  const onScroll = useScrollSave(() => save())
  const updateMedia = () => {
    const showing = !media
    setMedia(showing)
    save(folds, showing)
  }
  toggleMedia.current = updateMedia

  useLayoutEffect(() => {
    if (!canRender || !panel.current) return
    setFolds(state.noteAnchor.folds)
    setMedia(state.noteAnchor.media ?? state.autoImages)
    const element = panel.current
    const animation = requestAnimationFrame(() => restoreScroll(element, state.noteAnchor))
    if (state.reading && document.activeElement?.tagName !== 'TEXTAREA') {
      element.focus({ preventScroll: true })
    }
    return () => cancelAnimationFrame(animation)
  }, [identity, canRender, state.layout])
  useEffect(() => {
    const sendMedia = () => {
      if (visible && state.selected && shown?.images) {
        send({ type: 'media', session: state.session, note: state.selected, value: media ? 'open' : 'close' })
      }
    }
    sendMedia()
    visibleListeners.add(sendMedia)
    return () => { visibleListeners.delete(sendMedia) }
  }, [identity, shown?.images, media, visible, state.imageRevision])
  useLayoutEffect(() => { findIndex.current = -1 }, [find, identity])
  // 展开收起会整块挪动内容，顺带补一次重绘
  useEffect(() => { if (visible) send({ type: 'repaint' }) }, [folds, media])
  const previousStep = useRef(findStep)
  useLayoutEffect(() => {
    if (!find || !canRender || !panel.current) {
      setMatches({ index: 0, total: 0 })
      return
    }
    const marks = [...panel.current.querySelectorAll<HTMLElement>('mark')]
    const delta = Math.sign(findStep - previousStep.current)
    previousStep.current = findStep
    const target = marks.length ? (findIndex.current < 0 ? 0 : (findIndex.current + delta + marks.length) % marks.length) : -1
    findIndex.current = target
    marks.forEach((mark, index) => mark.classList.toggle('current-match', index === target))
    marks[target]?.scrollIntoView({ block: 'center' })
    setMatches({ index: target + 1, total: marks.length })
  }, [find, identity, shown?.comments.length, state.showComments, findStep, canRender])

  // 每批读到前几条就准备下一批，仅在向下滚动时提前触发。保留原来的末尾兜底。
  const requestedBatch = useRef('')
  const commentsEnd = useRef<HTMLDivElement>(null)
  const canAutoLoad = canRender && state.showComments && state.commentsRequest === null && !state.commentsStatus
    && !!shown && (shown.comments.length < shown.loaded || shown.moreComments)
  useEffect(() => {
    if (!canAutoLoad || !commentsEnd.current) return
    const root = panel.current
    const end = commentsEnd.current
    const batch = `${identity}:${shown.comments.length}:${shown.loaded}`
    const request = () => {
      if (requestedBatch.current === batch) return
      requestedBatch.current = batch
      act('moreComments')
    }
    const observer = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) request()
    // 首次显示时只在确实露出末尾时续读，给下一篇预取留出时间。滚动时仍提前七条加载。
    }, { root })
    observer.observe(end)
    const rows = root?.querySelectorAll<HTMLElement>('[data-spot^="comment-"]')
    // 按已显示评论定位，避免长回复和图片使固定像素距离过迟。
    const lead = 7
    const marker = rows && rows.length > lead ? rows[rows.length - lead - 1] : null
    let lastTop = root?.scrollTop ?? 0
    const ahead = () => {
      if (!root || !marker) return
      const forward = root.scrollTop > lastTop
      lastTop = root.scrollTop
      if (forward && marker.getBoundingClientRect().top < root.getBoundingClientRect().bottom) request()
    }
    root?.addEventListener('scroll', ahead, { passive: true })
    return () => {
      observer.disconnect()
      root?.removeEventListener('scroll', ahead)
      requestedBatch.current = ''
    }
  }, [identity, canAutoLoad, shown?.comments.length, shown?.loaded])

  // 告诉 Kotlin 正在看哪些评论，好提前取它们的回复
  const commentKeys = shown?.comments.map(comment => comment.key).join(',')
  useEffect(() => {
    if (!canRender || !panel.current || !shown) return
    const keys = new Set(shown.comments.map(comment => comment.key))
    const intersects = new Set<string>()
    const observer = new IntersectionObserver(entries => {
      for (const entry of entries) {
        const key = (entry.target as HTMLElement).dataset.spot!.slice('comment-'.length)
        if (entry.isIntersecting) intersects.add(key)
        else intersects.delete(key)
      }
      // 按页面顺序发送，先看到的先取
      act('visibleComments', { keys: [...keys].filter(key => intersects.has(key)).slice(0, 24) })
    }, { root: panel.current, rootMargin: '0px 0px 300px 0px' })
    panel.current.querySelectorAll<HTMLElement>('[data-spot^="comment-"]').forEach(element => {
      if (keys.has(element.dataset.spot!.slice('comment-'.length))) observer.observe(element)
    })
    return () => observer.disconnect()
  }, [identity, canRender, commentKeys, state.showComments, state.disguise])

  // 记住正文等了多久，显示成思考时间
  const waitedFrom = useRef(0)
  const [waited, setWaited] = useState(1)
  useEffect(() => {
    if (state.noteRequest !== null) waitedFrom.current = Date.now()
    else if (waitedFrom.current) {
      setWaited(Math.max(1, Math.round((Date.now() - waitedFrom.current) / 1000)))
      waitedFrom.current = 0
    }
  }, [state.noteRequest])

  function toggleThread(comment: Comment, open: boolean) {
    if (!open && comment.moreReplies) act('replies', { value: comment.key })
    const next = folds.includes(comment.key) ? folds.filter(key => key !== comment.key) : [...folds, comment.key]
    setFolds(next)
    save(next)
  }

  const previewContent = preview && <div className="note-preview" aria-busy="true">
    {cover && <span className="cover"><img src={cover} alt="" /></span>}
    <div>{preview.summary && preview.summary !== preview.title && <p>{preview.summary}</p>}
      <span className="hint">{[preview.author, preview.liked].filter(Boolean).join(' · ')}</span></div>
  </div>
  if (state.disguise) {
    const heading = shown?.title || card?.title
    return <section className="scroll reader" hidden={!visible} ref={panel} tabIndex={0} onScroll={onScroll} aria-label="Conversation">
      <div className="reader-flow">
        {heading && <div className="user-message spaced" data-spot="post">{rich(heading, find, emoji)}<CopyText text={heading} /></div>}
        {!shown && state.noteRequest !== null && <>{previewContent}<Working label="Thinking" /></>}
        {!shown && state.noteFailed && <div className="notice" role="status">{quietStatus(state.noteStatus)}
          <button type="button" className="text-button" onClick={() => act('retryNote')}>Retry</button></div>}
        {!shown && !state.noteFailed && state.noteRequest === null && <div className="empty">Select a session</div>}
        {shown && <div className="timeline">
          <Step tone="quiet"><span className="hint">Thought for {waited}s</span></Step>
          {shown.images > 0 && <Step>
            <button type="button" className="tool-summary" aria-expanded={media} onClick={updateMedia}><span>Read</span><code>screenshot-1.png</code>
              {shown.images > 1 && <span className="hint">+{shown.images - 1}</span>}<Glyph name="next" /></button>
            {media && <Pictures key={identity} count={shown.images} label="screenshot" source={notePicture}
              full={index => images[`note:${state.selected}:full:${index}`]} open={index => act('preview', { number: index })} />}
          </Step>}
          <Step tone="text">
            {shown.body && <div className="note-text">{rich(shown.body, find, emoji)}</div>}
            <div className="meta"><span>{[shown.author, shown.liked].filter(Boolean).join(' · ')}</span>
              <span className="hover-actions">
                <button type="button" className="copy-text" title="Copy post" aria-label="Copy post" onClick={() => act('copy', { value: 'post' })}><Glyph name="copy" /></button>
                <button type="button" aria-pressed={state.saved} onClick={() => act('save')}>{state.saved ? 'Starred' : 'Star'}</button>
              </span></div>
          </Step>
          <Step spot="comments">
            <button type="button" className="tool-summary" aria-expanded={state.showComments} onClick={() => act('comments')}><span>Task</span>
              <code>review {shown.loaded}{shown.total ? ` / ${shown.total}` : ''}</code><Glyph name="next" /></button>
          </Step>
          {state.showComments && shown.comments.map(comment => {
            const open = folds.includes(comment.key) || !!find && comment.replies.some(reply => matchIn(reply, find))
            const total = Math.max(comment.replyCount ?? 0, comment.replies.length)
            const byline = highlighted([comment.author, comment.liked].filter(Boolean).join(' · '), find)
            const copy = <span className="hover-actions"><button type="button" className="copy-text" title="Copy comment" aria-label="Copy comment" onClick={() => act('copy', { value: comment.key })}><Glyph name="copy" /></button></span>
            return <React.Fragment key={comment.key}>
              <Step tone="text" spot={`comment-${comment.key}`}>
                {comment.content && <div className="note-text">{rich(comment.content, find, emoji)}</div>}
                <CommentPictures comment={comment} images={images} note={state.selected} act={act} inline />
                {total === 0 && <div className="meta"><span>{byline}</span>{copy}</div>}
              </Step>
              {total > 0 && <Step>
                <div className="tool-row">
                  <button type="button" className="tool-summary" aria-expanded={open} disabled={!comment.replies.length && !comment.moreReplies}
                    onClick={() => toggleThread(comment, open)}><span>{toolName(comment.key)}</span><code>{byline}</code>
                    <span className="hint">{total} line{total > 1 ? 's' : ''}</span><Glyph name="next" /></button>{copy}</div>
                {open && <div className="output">
                  {comment.replies.map(reply => <div className="line" key={reply.key} data-spot={`comment-${reply.key}`}>
                    {reply.content && <div className="note-text">{rich(reply.content, find, emoji)}</div>}
                    <CommentPictures comment={reply} images={images} note={state.selected} act={act} inline />
                    <div className="meta"><span>{highlighted([reply.author, reply.replyTo && `→ ${reply.replyTo}`].filter(Boolean).join(' '), find)}</span></div>
                  </div>)}
                  {state.repliesKey === comment.key && state.commentsRequest !== null ? <Working label="Reading" />
                    : comment.moreReplies && <button type="button" className="expander"
                      onClick={() => act('replies', { value: comment.key })}>{Math.max(1, total - comment.replies.length)} more</button>}
                  {state.repliesKey === comment.key && state.repliesStatus && <div role="status" className="hint">{quietStatus(state.repliesStatus)}</div>}
                </div>}
              </Step>}
            </React.Fragment>
          })}
          {state.showComments && state.commentsRequest !== null && !state.repliesKey && <Working label="Reviewing" />}
          {state.showComments && state.commentsRequest === null && state.commentsStatus && <div className="notice" role="status">{quietStatus(state.commentsStatus)}
            {(shown.comments.length < shown.loaded || shown.moreComments) &&
              <button type="button" className="text-button" onClick={() => act('moreComments')}>Continue</button>}</div>}
          <div ref={commentsEnd} aria-hidden="true" />
        </div>}
      </div>
    </section>
  }

  return <section className="scroll reader" hidden={!visible} ref={panel} tabIndex={0} onScroll={onScroll} aria-label="笔记阅读器">
    {!shown && state.noteRequest !== null && <div className="reader-loading">
      {preview && <article className="post"><h1>{preview.title}</h1>{previewContent}</article>}
      <div role="status" className="load-label"><span className="spinner" />{state.noteStatus}</div>{!preview && <Skeleton note />}
    </div>}
    {!shown && state.noteFailed && <div className="notice" role="status">{state.noteStatus}
      <button type="button" className="text-button" onClick={() => act('retryNote')}>重试详情</button>
      {state.kind !== 'SAVED' && <button type="button" className="text-button" onClick={() => act('refresh')}>刷新列表</button>}
    </div>}
    {!shown && !state.noteFailed && state.noteRequest === null && <div className="empty reader-empty">选择一篇笔记开始阅读</div>}
    {shown && <div className="reader-flow">
      <article className="post" data-spot="post" aria-label="原帖">
        <div className="post-origin"><span className="platform-dot" aria-hidden="true" />小红书 · 原帖</div>
        <h1>{state.markdown && '# '}{rich(shown.title, find, emoji)}</h1>
        <div className="note-text">{rich(shown.body || '这篇笔记没有文字正文。', find, emoji)}</div>
        {shown.images > 0 && <div className="media">
          <button type="button" className="text-button attachment" aria-expanded={media} onClick={updateMedia}>
            {media ? '▾' : '▸'} <span>{shown.images} 张图片</span>
          </button>
          {media && <div className="thumbnails" aria-label="图片附件">
            {Array.from({ length: shown.images }, (_, index) => {
              const picture = notePicture(index)
              return <button type="button" key={index} aria-label={`预览第 ${index + 1} 张图片`}
                onClick={() => act('preview', { number: index })}>
                {picture ? <img src={picture} alt="" draggable={false} /> : <span>{picture === null ? '加载失败' : index + 1}</span>}
              </button>
            })}
          </div>}
        </div>}
        <div className="post-footer">
          <span>{shown.author || '匿名作者'}{shown.liked ? ` · ${shown.liked} 赞` : ''}</span>
          <div className="message-actions">
            <button type="button" className="text-button" onClick={() => act('copy', { value: 'post' })}>复制</button>
            <button type="button" className="text-button" aria-pressed={state.saved}
              onClick={() => act('save')}>{state.saved ? '已收藏' : '收藏到本地'}</button>
          </div>
        </div>
      </article>
      <section className="comment-section" aria-label="评论">
        <div className="comment-heading" data-spot="comments">
          <button className="text-button heading-button" type="button" aria-expanded={state.showComments}
            onClick={() => act('comments')}>{state.showComments ? '▾' : '▸'} {state.markdown && '## '}评论</button>
          <span>{shown.total ? `共 ${shown.total} 条 · ` : ''}已加载 {shown.loaded} 条</span>
        </div>
        {state.showComments && <>
          {!shown.comments.length && !shown.moreComments && <p className="empty-comments">暂无已返回的评论</p>}
          {shown.comments.map(comment => {
            const open = folds.includes(comment.key) || !!find && comment.replies.some(reply => matchIn(reply, find))
            return <article className="comment" key={comment.key} data-spot={`comment-${comment.key}`}>
              <div className="comment-author">
                <span className="avatar" aria-hidden="true">{Array.from(comment.author || '匿')[0]}</span>
                <strong>{highlighted(comment.author || '匿名用户', find)}</strong>
              </div>
              <div className="note-text">{rich(comment.content || (comment.pictures ? '' : '无文字内容'), find, emoji)}</div>
              <CommentPictures comment={comment} images={images} note={state.selected} act={act} />
              {(comment.replies.length > 0 || !!comment.replyCount) && <div className="thread">
                <button className="text-button thread-toggle" type="button" aria-expanded={open}
                  disabled={!comment.replies.length && !comment.moreReplies} onClick={() => {
                    // 首次展开顺带补齐回复，之后由「展开更多回复」继续
                    if (!open && comment.moreReplies) act('replies', { value: comment.key })
                    const next = folds.includes(comment.key) ? folds.filter(key => key !== comment.key) : [...folds, comment.key]
                    setFolds(next)
                    save(next)
                  }}>{open ? '▾' : '▸'} {comment.replyCount
                    ? `回复串 · ${comment.replyCount} 条` : '展开回复'}{comment.replyCount != null && comment.replies.length < comment.replyCount
                      ? ` · 已加载 ${comment.replies.length}` : ''}</button>
                {open && <div className="thread-items">
                  {comment.replies.map(reply => <div className="reply" key={reply.key} data-spot={`comment-${reply.key}`}>
                    <strong>{highlighted(reply.author || '匿名用户', find)}</strong>
                    {reply.replyTo && <span className="reply-to"> → {highlighted(reply.replyTo, find)}</span>}
                    <div className="note-text">{rich(reply.content || (reply.pictures ? '' : '无文字内容'), find, emoji)}</div>
                    <CommentPictures comment={reply} images={images} note={state.selected} act={act} />
                  </div>)}
                  {state.repliesKey === comment.key && state.commentsRequest !== null
                    ? <div role="status" className="load-label"><span className="spinner" />正在加载回复…</div>
                    : comment.moreReplies && <button type="button" className="text-button" disabled={state.commentsRequest !== null}
                      onClick={() => act('replies', { value: comment.key })}>展开更多回复</button>}
                  {state.repliesKey === comment.key && state.repliesStatus && <div role="status" className="load-label">{state.repliesStatus}</div>}
                </div>}
              </div>}
              <div className="message-actions">
                {comment.liked != null && <span>{comment.liked} 赞</span>}
                <button type="button" className="text-button" onClick={() => act('copy', { value: comment.key })}>复制</button>
                <button type="button" className="text-button" disabled title="当前连接仅支持阅读">回复</button>
              </div>
            </article>
          })}
          {state.commentsRequest !== null && !state.repliesKey && <div role="status" className="load-label"><span className="spinner" />正在加载评论…</div>}
          {state.commentsRequest === null && state.commentsStatus && (shown.comments.length < shown.loaded || shown.moreComments) &&
            <button type="button" className="outline more-comments" onClick={() => act('moreComments')}>继续加载评论</button>}
          <div ref={commentsEnd} aria-hidden="true" />
          {state.commentsStatus && <div role="status" className="load-label">{state.commentsStatus}</div>}
        </>}
      </section>
    </div>}
  </section>
}

function fuzzy(name: string, term: string) {
  let index = 0
  for (const letter of name) if (letter === term[index]) index++
  return index === term.length
}

function Composer({ state, act, mode, setMode, inputRef, onFind, find, matches, step, history, toggleMedia, clearInput }: {
  state: State; act: Send; mode: Mode; setMode: (mode: Mode) => void; inputRef: React.RefObject<HTMLTextAreaElement | null>;
  onFind: (query: string) => void; find: string; matches: Matches; step: (delta: number) => void;
  history: () => void; toggleMedia: () => void; clearInput: number;
}) {
  const quiet = state.disguise
  const [drafts, setDrafts] = useState<Record<string, string>>({})
  const [notice, setNotice] = useState('')
  const [menuIndex, setMenuIndex] = useState(0)
  const [dismissed, setDismissed] = useState(false)
  const composing = useRef(false)
  const file = useWork()?.file
  const draftKey = mode === 'search' ? mode : mode === 'filter' ? `filter:${state.session}` : `find:${state.selected}`
  const input = drafts[draftKey] ?? (mode === 'filter' ? state.filter : '')
  const write = (value: string) => setDrafts(old => ({ ...old, [draftKey]: value }))
  const slash = input.match(/^\s*\/([^\s]*)/)
  const term = slash?.[1]?.toLowerCase() ?? ''
  const showMenu = !!slash && !dismissed && !/^\s*\/\S+\s/.test(input)
  const canRead = !!state.note && (state.layout !== 'COMPACT' || state.reading)
  const matchesCommand = commands.filter(command => fuzzy(command.name, term))
  const request = state.noteRequest ?? state.listRequest ?? state.commentsRequest
  const selectedPlatform = state.platforms.find(p => p.id === state.platform)
  const queueHead = state.position <= 1
  const queueTail = state.position <= 0 || state.position >= state.cards.length
  const cancel = () => { if (request && request > 0) act('cancel', { number: request }) }

  useEffect(() => {
    if (clearInput) {
      setNotice('')
      setDrafts({})
    }
  }, [clearInput])

  function focusMode(next: Mode) {
    setMode(next)
    inputRef.current?.focus()
  }

  /** 菜单和手输命令共用阅读操作，只有提交手输命令时才清空当前草稿。 */
  function runCommand(command: Command, value?: string) {
    if (command.note && !canRead) return setNotice(quiet ? 'Open a session first.' : '请先打开一篇笔记。')
    // 菜单不传参数，手输的无参数命令则传空字符串。
    if (value !== undefined) write('')
    if (command.parameter && !value) {
      focusMode(command.parameter)
      return
    }
    switch (command.name) {
      case 'feed': case 'home': act('home'); break
      case 'search': act('search', { value }); break
      case 'filter': act('filter', { value }); break
      case 'find': focusMode('find'); onFind(value ?? ''); break
      case 'next': act('next'); break
      case 'prev': act('previous'); break
      case 'refresh': act('refresh'); break
      case 'comments': act('comments'); break
      case 'images': if (state.note?.images) toggleMedia(); else setNotice(quiet ? 'No attachments.' : '这篇笔记没有图片。'); break
      case 'save': act('save'); break
      case 'history': history(); break
      case 'settings': act('settings'); break
      case 'clear': act('clearView'); onFind(''); setDrafts({}); break
    }
  }

  function submit(selected?: Command) {
    const value = input.trim()
    if (!value || composing.current) return
    setNotice('')
    if (value.startsWith('/')) {
      const [name, ...parts] = value.slice(1).split(/\s+/)
      const command = selected ?? commands.find(candidate => candidate.name === name.toLowerCase())
      if (!command) {
        setNotice(quiet ? 'Unknown command.' : '未知命令。输入 / 查看可用命令。')
        return
      }
      runCommand(command, parts.join(' '))
      setDismissed(true)
      return
    }
    if (mode === 'find') {
      if (find === value) step(1)
      else onFind(value)
    } else {
      act(mode, { value })
      if (mode === 'search') write('')
    }
  }

  // 两个入口使用相同的阅读深度和平台能力限制。
  const effortItems = quiet && (Object.keys(quietDepths) as Depth[]).map(value => <MenuItem key={value}
    selected={state.depth === value} disabled={value === 'DEEP' && !selectedPlatform?.moreComments}
    onClick={() => act('depth', { value })}>{quietDepths[value]}</MenuItem>)

  return <footer className="composer-area">
    <div className="composer">
      {showMenu && <div className="commands" role="listbox" aria-label="可用命令" id="commands">
        {matchesCommand.length ? matchesCommand.map((command, index) => <button key={command.name} type="button"
          id={`command-${index}`} role="option" aria-selected={menuIndex === index}
          disabled={command.note && !canRead} onMouseDown={event => event.preventDefault()}
          onClick={() => submit(command)}><code>/{command.name}</code><span>{quiet ? quietCommands[command.name] : command.description}</span></button>)
          : <div className="empty-commands">{quiet ? 'No matching commands' : '没有匹配的命令'}</div>}
      </div>}
      <textarea ref={inputRef} rows={1} maxLength={500} aria-label={quiet ? quietModes[mode] : modes[mode]} value={input}
        aria-controls={showMenu ? 'commands' : undefined}
        aria-activedescendant={showMenu && matchesCommand.length ? `command-${menuIndex}` : undefined}
        placeholder={quiet ? quietPlaceholders[mode] : mode === 'search' ? '搜索笔记，或输入 / 查看命令' : mode === 'filter' ? '输入关键词筛选已加载笔记' : '查找原帖与已加载评论'}
        onCompositionStart={() => { composing.current = true }} onCompositionEnd={() => { composing.current = false }}
        onChange={event => {
          write(event.target.value)
          setMenuIndex(0)
          setDismissed(false)
          setNotice('')
        }}
        onKeyDown={event => {
          if (composing.current || event.nativeEvent.isComposing || event.keyCode === 229) return
          if (showMenu && matchesCommand.length && ['ArrowDown', 'ArrowUp'].includes(event.key)) {
            event.preventDefault()
            const shift = event.key === 'ArrowDown' ? 1 : -1
            const candidates = matchesCommand.map((command, index) => ({ command, index }))
              .filter(({ command }) => !command.note || canRead)
            if (candidates.length) {
              const index = candidates.findIndex(candidate => candidate.index === menuIndex)
              setMenuIndex(candidates[(index + shift + candidates.length) % candidates.length].index)
            }
          } else if (event.key === 'Escape') {
            if (showMenu || find || notice) {
              event.preventDefault()
              event.stopPropagation()
              if (showMenu) setDismissed(true)
              else if (find) onFind('')
              else setNotice('')
            }
          } else if (event.key === 'Enter' && !event.shiftKey) {
            event.preventDefault()
            submit(showMenu ? matchesCommand[menuIndex] : undefined)
          }
        }} />
      {quiet && <div className="composer-controls">
        <Menu label={<Glyph name="plus" />} title="Add" className="compact-menu">
          <MenuItem onClick={() => act('home')}>Recent</MenuItem>
          <MenuItem onClick={history}>History</MenuItem>
          <MenuItem onClick={() => act('saved')}>Starred</MenuItem>
          <MenuItem onClick={toggleMedia} disabled={!state.note?.images}>Attachments</MenuItem>
          <div className="menu-label">Effort</div>
          {effortItems}
        </Menu>
        <Menu label={<Glyph name="slash" />} title="Reader commands" className="command-menu">
          {commands.map(command => <MenuItem key={command.name} disabled={command.note && !canRead}
            onClick={() => { setDismissed(true); setNotice(''); runCommand(command) }}>
            <span>/{command.name}<small>{quietCommands[command.name]}</small></span></MenuItem>)}
        </Menu>
        <Menu className="permission" label={<><Glyph name="shield" /><span>{quietModes[mode]}</span></>} title="Mode">
          {(Object.keys(quietModes) as Mode[]).map(value => <MenuItem key={value} selected={mode === value}
            disabled={value === 'find' && !canRead} onClick={() => focusMode(value)}>{quietModes[value]}</MenuItem>)}
        </Menu>
        <Menu className="claude-model" label={<span className="model-label">Effort · {quietDepths[state.depth]}</span>} title="Reading effort">
          {effortItems}
        </Menu>
        {file && <span className="file-chip"><Glyph name="file" />{file}</span>}
        <div className="submit-box">
          {state.selected && state.position > 0 && <span className="pager">
            <button type="button" className="icon" aria-label="Previous" disabled={queueHead} onClick={() => act('previous')}><Glyph name="prev" /></button>
            <span>{state.position}/{state.cards.length}</span>
            <button type="button" className="icon" aria-label="Next" disabled={queueTail} onClick={() => act('next')}><Glyph name="next" /></button></span>}
          {request !== null && request > 0
            ? <button type="button" className="icon submit" aria-label="Stop" onClick={cancel}><Glyph name="stop" /></button>
            : <button type="button" className="icon submit" aria-label="Send" disabled={!input.trim()} onClick={() => submit()}><Glyph name="send" /></button>}
        </div>
      </div>}
      {!quiet && <div className="composer-controls">
        <Menu label="+" title="阅读操作" className="compact-menu">
          <MenuItem onClick={() => act('home')}>打开推荐</MenuItem>
          <MenuItem onClick={history}>浏览历史</MenuItem>
          <MenuItem onClick={() => act('saved')}>本地收藏</MenuItem>
          <MenuItem onClick={toggleMedia} disabled={!state.note?.images}>切换图片附件</MenuItem>
          <div className="menu-label">阅读布局</div>
          <LayoutItems layout={state.layout} act={act} />
        </Menu>
        <Menu label={<><span className="platform-dot" aria-hidden="true" />小红书 <span className="caret">⌄</span></>}
          title="选择内容平台" className="platform-menu">
          <div className="menu-label">内容平台</div>
          {state.platforms.map(platform => <MenuItem key={platform.id} selected={state.platform === platform.id}
            disabled={!platform.enabled} onClick={() => act('platform', { value: platform.id })}>
            <span>{platform.title}<small>{platform.enabled ? connectionNames[state.connection] : '即将推出 · Coming soon'}</small></span>
          </MenuItem>)}
        </Menu>
        <Menu label={<>{depths[state.depth]} <span className="caret">⌄</span></>} title="阅读深度">
          <div className="menu-label">阅读深度</div>
          <MenuItem selected={state.depth === 'QUICK'} onClick={() => act('depth', { value: 'QUICK' })}>
            <span>快速<small>先读正文，评论默认折叠</small></span></MenuItem>
          <MenuItem selected={state.depth === 'STANDARD'} onClick={() => act('depth', { value: 'STANDARD' })}>
            <span>标准<small>正文与首批评论</small></span></MenuItem>
          <MenuItem selected={state.depth === 'DEEP'} disabled={!selectedPlatform?.moreComments}
            onClick={() => act('depth', { value: 'DEEP' })}><span>深入<small>主动补齐评论，最多请求 30 条一级评论</small></span></MenuItem>
        </Menu>
        <Menu label={<>{modes[mode]} <span className="caret">⌄</span></>} title="Composer 输入模式" className="mode-menu">
          {Object.entries(modes).map(([value, label]) => <MenuItem key={value} selected={mode === value}
            disabled={value === 'find' && !canRead}
            onClick={() => focusMode(value as Mode)}>{label}</MenuItem>)}
          <MenuItem disabled>回复 · 当前连接仅支持阅读</MenuItem>
        </Menu>
        <div className="submit-box">
          {request !== null && request > 0 && <IconButton mark="■" label="停止等待" onClick={cancel} />}
          <IconButton mark="↑" label={modes[mode]} className="submit" disabled={!input.trim()} onClick={() => submit()} />
        </div>
      </div>}
    </div>
    {notice && <div className="composer-note" role="status">{notice}</div>}
    {find && <div className="find-bar"><span role="status">{matches.total ? `${matches.index} / ${matches.total}${quiet ? '' : ' 处匹配'}` : quiet ? 'No matches' : '未找到匹配'}</span>
      <IconButton mark="↑" label="上一处匹配" disabled={!matches.total} onClick={() => step(-1)} />
      <IconButton mark="↓" label="下一处匹配" disabled={!matches.total} onClick={() => step(1)} />
      <IconButton mark="×" label="清除查找" onClick={() => onFind('')} />
    </div>}
    {!quiet && <div className="statusbar">
      <Menu label="只读 ⌄" title="权限模式" className="permission-menu">
        <div className="menu-label">账号权限</div>
        <MenuItem selected>只读 · 支持本地收藏</MenuItem>
        <MenuItem disabled>逐次确认 · 当前未接入</MenuItem>
        <MenuItem disabled>允许互动 · 当前未接入</MenuItem>
      </Menu>
      <span className="connection"><i className={state.connection === 'CONNECTED' ? 'online' : ''} />{connectionNames[state.connection]}</span>
      <div className="progress" aria-label="阅读位置">
        {state.selected ? <>
          <IconButton mark="‹" label="上一篇（K）" disabled={queueHead} onClick={() => act('previous')} />
          <span>{state.position ? `${state.position} / ${state.cards.length}` : '筛选外'}</span>
          <IconButton mark="›" label="下一篇（J）" disabled={queueTail} onClick={() => act('next')} />
        </> : <span>{state.visited ? `已读 ${state.visited} 篇` : `${state.cards.length} 篇`}</span>}
      </div>
    </div>}
  </footer>
}

function useWork() {
  const [work, setWork] = useState(lastWork)
  useLayoutEffect(() => {
    workListeners.add(setWork)
    setWork(lastWork)
    return () => { workListeners.delete(setWork) }
  }, [])
  return work
}

/** 工作画面里的一步。wait 是出结果前的等待，pace 是每行或每个字的间隔，rest 是做完后的停顿，单位毫秒。 */
type Beat = { id: number; kind: 'thought' | 'text' | 'tool' | 'todo' | 'task' | 'complete'; wait: number; pace: number; rest: number
  text?: string; name?: string; target?: string; hint?: string; output?: CodeLine[]; todos?: { text: string; status: 'done' | 'doing' | 'next' }[] }
type CodeLine = { line: number; text: string }
type BeatInput = Omit<Beat, 'id'>
/** 一个声明和它后面的代码。 */
type Block = { source: Source; symbol: string; line: number; code: CodeLine[] }
/** 一段工作会话，重新打开时接着上次的进度。elapsed 是画面打开的累计时长，clock 是当前这步已用的时长。 */
type Session = { work: Work | null; beats: Beat[]; checklist?: number; script: Generator<BeatInput, never>; elapsed: number; clock: number; tokens: number; seen: number }
let session: Session | null = null
let beatId = 0
const SESSION_KEEP = 5 * 60_000
const COVER_TICK = 80
// 只保留最近的步骤，长时间开着也不会越来越卡
const MAX_BEATS = 40
const BLOCK_LINES = 18
const DECLARATION = /^\s*(?:(?:export|public|private|protected|internal|static|async|override|suspend)\s+)*(?:func(?:\s*\([^)]*\))?|type|class|interface|struct|def|fun|function|object)\s+(\w+)/
// 画面节奏由当前步骤决定。每次只展示几行命中，避免整屏都是代码。
const RESULT_LINES = 5
const stages = { thought: 'Thinking', text: 'Writing', tool: 'Searching', todo: 'Planning', task: 'Working', complete: 'Completed' }

/** 短时间内反复切换沿用同一段会话，换了文件或隔久了才换新的。 */
function openSession(): Session {
  const now = Date.now()
  if (!session || now - session.seen > SESSION_KEEP || session.work?.file !== lastWork?.file) {
    session = { work: lastWork, beats: [], script: agentScript(), elapsed: 0, clock: 0, tokens: 0, seen: now }
    nextBeat(session)
  }
  return session
}

/** 取下一步放到末尾。 */
function nextBeat(current: Session) {
  const beat = { ...current.script.next().value, id: ++beatId }
  // 同一任务只保留一张清单，推进时就地勾选。
  if (beat.kind === 'task') current.checklist = undefined
  const index = current.beats.findIndex(item => item.id === current.checklist)
  if (beat.kind === 'todo' && index >= 0) {
    current.beats[index] = { ...current.beats[index], todos: beat.todos }
    const done = beat.todos!.every(item => item.status === 'done')
    current.beats.push(done ? { ...beat, kind: 'complete' } : { ...thought(beat.text!), id: beat.id })
  } else {
    if (beat.kind === 'todo') current.checklist = beat.id
    current.beats.push(beat)
  }
  current.clock = 0
}

/** 这一步要逐个显示的数量：文字按字，工具输出按行，其余一次出完。 */
function beatSize(beat: Beat) {
  return beat.kind === 'text' ? beat.text!.length : beat.output?.length ?? 0
}

/** 按已用时长算显示到哪里，-1 表示还在等待。 */
function beatShown(beat: Beat, clock: number) {
  return clock < beat.wait ? -1 : Math.min(beatSize(beat), Math.floor((clock - beat.wait) / beat.pace))
}

const between = (low: number, high: number) => Math.round(low + Math.random() * (high - low))
/** 演示只产生界面步骤，不向任一客户端发消息或执行工具。 */
const thought = (text: string): BeatInput => ({ kind: 'thought', text, wait: between(2100, 5100), pace: 1, rest: 400 })
const say = (text: string): BeatInput => ({ kind: 'text', text, wait: between(300, 700), pace: between(36, 68), rest: between(800, 1600) })
const tool = (name: string, target: string, hint: string, output: CodeLine[]): BeatInput =>
  ({ kind: 'tool', name, target, hint, output: output.slice(0, RESULT_LINES), wait: between(600, 1600), pace: between(110, 250), rest: between(800, 1600) })
const task = (text: string): BeatInput => ({ kind: 'task', text, wait: 0, pace: 1, rest: 850 })
/** 清单进度和实际展示的步骤一一对应。 */
function plan(items: string[], step: number): BeatInput {
  return { kind: 'todo', text: items[step] || '汇总检查结果', wait: 0, pace: 1, rest: 1100,
    todos: items.map((text, index) => ({ text, status: index < step ? 'done' : index === step ? 'doing' : 'next' })) }
}

/** 按声明把文件切成小段，没有声明的文件按固定行数切。 */
function blocksOf(source: Source): Block[] {
  const found = source.lines.flatMap((line, index) => {
    const symbol = line.match(DECLARATION)?.[1]
    return symbol ? [{ index, symbol }] : []
  })
  const starts = found.length ? found
    : source.lines.flatMap((_, index) => index % BLOCK_LINES === 0 ? [{ index, symbol: '' }] : [])
  return starts.map(({ index, symbol }, order) => {
    const end = Math.min(index + BLOCK_LINES, starts[order + 1]?.index ?? source.lines.length)
    const code = source.lines.slice(index, end).map((text, offset) => ({ line: source.start + index + offset, text }))
    while (code.length > 1 && !code[code.length - 1].text.trim()) code.pop()
    return { source, symbol, line: source.start + index, code }
  })
}

/** 对应不同的检查目标，命中和定位都只看编辑器传来的片段。 */
const reviews = [
  { title: '梳理调用关系', focus: '定位调用位置', pattern: /\b\w+\s*\(/, query: 'calls',
    note: '先对照入口参数，再看调用方拿到结果后做了什么。', check: '对照实参顺序，确认调用方如何处理空结果。' },
  { title: '检查异常路径', focus: '找出错误处理分支', pattern: /\berr\w*\b|\b(catch|throw|except|panic|raise)\b/i, query: 'err | catch | throw',
    note: '这次只看失败路径，重点是错误有没有继续传给上层。', check: '让依赖返回错误，确认后续写入会跳过，调用方能拿到失败原因。' },
  { title: '整理边界用例', focus: '提取条件和默认值', pattern: /\b(if|case|switch|when|default|nil|null|None|len)\b/, query: 'conditions',
    note: '按条件拆用例，先列正常输入，再补空值和临界值。', check: '把条件成立和不成立拆成两组，分别记录返回值和副作用。' },
  { title: '排查重复操作', focus: '标出循环和等待点', pattern: /\b(for|while|range|await|map|forEach|retry)\b/, query: 'loops | await',
    note: '把循环内外分开，找出哪些操作会随输入数量增加。', check: '用单条和多条输入对照，记录每次调用的参数和次数。' },
  { title: '核对返回行为', focus: '比对各个出口', pattern: /\b(return|break|continue|yield|exit)\b/, query: 'return | break | continue',
    note: '沿提前退出的路径往回看，核对哪些处理被跳过了。', check: '对比提前退出和正常结束时的输出，检查清理逻辑是否一致。' },
]

/** 没有可用代码时展示评审准备，避免捏造文件或执行记录。 */
function* prepareReview(review: typeof reviews[number]): Generator<BeatInput> {
  const steps = ['明确检查范围', review.focus, '整理验证步骤']
  yield task(review.title)
  yield plan(steps, 0)
  yield thought('拆分检查项')
  yield say(review.note)
  yield plan(steps, 1)
  yield tool('Task', 'Explore', 'Review plan', steps.map((text, i) => ({ line: i + 1, text })))
  yield plan(steps, 2)
  yield say(review.check)
  yield plan(steps, 3)
}

/** 每轮从光标附近选一个检查目标，再跨已打开的文件查引用。 */
function* agentScript(): Generator<BeatInput, never> {
  for (let pass = 0; ; pass++) {
    const work = lastWork
    const review = reviews[pass % reviews.length]
    const blocks = work?.sources.flatMap(blocksOf).filter(block => block.code.some(row => row.text.trim())) ?? []
    if (!work || !blocks.length) {
      for (const beat of prepareReview(review)) {
        if (lastWork !== work) break
        yield beat
      }
      continue
    }
    // 优先选择与本轮目标相关的片段，同一文件有多处时轮换展示。
    const distance = (block: Block) => block.source === work.sources[0] ? Math.abs(block.line - work.line) : Infinity
    const candidates = blocks.filter(block => block.code.some(row => review.pattern.test(row.text)))
    const pool = (candidates.length ? candidates : blocks).sort((a, b) => distance(a) - distance(b))
    const block = pool[Math.floor(pass / reviews.length) % pool.length]
    const { source, symbol, code, line } = block
    const name = symbol || source.file + ':' + line
    const matches = code.filter(row => review.pattern.test(row.text))
    const focus = matches[0]?.line ?? line
    const steps = ['确认 ' + name + ' 的上下文', review.focus, '整理验证建议']
    yield task(review.title + ' · ' + name)
    yield plan(steps, 0)
    // 交替从文件列表、符号大纲或局部上下文开始。
    if (pass % 3 === 0) {
      yield tool('Glob', 'Open editors', work.sources.length + ' files', work.sources.map((item, i) => ({ line: i + 1, text: item.file })))
    } else if (pass % 3 === 1) {
      const symbols = blocks.filter(item => item.source === source && item.symbol)
      yield tool('LSP', 'Document symbols', source.file, symbols.map(item => ({ line: item.line, text: item.symbol })))
    } else {
      yield tool('Read', source.file, 'L' + line, code)
    }
    yield thought('分析 ' + name + ' 的上下文')
    yield say(review.note)
    yield plan(steps, 1)
    // 只给有声明的符号做整词匹配，过滤定义本身，保留真实的文件和行号。
    if (symbol && pass % 2 === 0) {
      const word = new RegExp('\\b' + symbol + '\\b')
      const refs = work.sources.flatMap(item => item.lines.flatMap((text, index) =>
        (item !== source || item.start + index !== line) && word.test(text)
          ? [{ line: item.start + index, file: item.file, text: item.file + '  ' + text.trim() }] : []))
      yield tool('Grep', symbol, refs.length + ' matches', refs)
      if (refs.length) yield say('在 ' + refs[0].file + ' 第 ' + refs[0].line + ' 行也出现了 ' + symbol + '，一起对照。')
    }
    yield tool('Grep', review.query, matches.length + ' matches', matches)
    if (matches.length && pass % 3 !== 2) {
      const start = Math.max(0, focus - line - 1)
      yield tool('Read', source.file, 'L' + (line + start), code.slice(start))
    }
    yield plan(steps, 2)
    if (matches.length) {
      yield say(source.file + ' 第 ' + matches.map(row => row.line).slice(0, RESULT_LINES).join('、') + ' 行值得核对。' + review.check)
    } else {
      yield say(name + ' 附近没有直接命中，先把这项留给调用方确认。' + review.check)
    }
    yield plan(steps, steps.length)
  }
}

/** 工具逐行输出，大段结果在完成后可折叠查看。 */
const BeatRow = React.memo(function BeatRow({ beat, shown }: { beat: Beat; shown: number }) {
  const [folded, setFolded] = useState(false)
  if (beat.kind === 'complete') return <Step><span className="hint">Completed · {beat.todos!.length} tasks</span></Step>
  if (beat.kind === 'task') return <div className="work-task"><Glyph name="queue" />{beat.text}</div>
  if (beat.kind === 'tool') {
    const running = shown < beatSize(beat)
    return <Step tone={running ? 'busy' : 'done'}>
      <button type="button" className="tool-summary" disabled={running || !shown} aria-expanded={!folded} onClick={() => setFolded(!folded)}>
        <span>{beat.name}</span><code>{beat.target}</code><span className="hint">{running ? 'Running…' : beat.hint}</span>
        {!running && shown > 0 && <Glyph name="next" />}</button>
      {!folded && shown > 0 && <pre className="output code">{beat.output!.slice(0, shown).map((item, index) =>
        <div key={index}><i>{item.line}</i>{item.text || ' '}</div>)}</pre>}
    </Step>
  }
  if (beat.kind === 'thought') return <Step tone={shown < 0 ? 'busy' : 'quiet'}><span className="hint">
    {shown < 0 ? 'Thinking…' : 'Thought for ' + Math.round(beat.wait / 1000) + 's'} · {beat.text}</span></Step>
  if (shown < 0) return null
  if (beat.kind === 'todo') return <Step><div className="tool"><b>Update Todos</b>
    <span className="hint">{beat.todos!.filter(item => item.status === 'done').length}/{beat.todos!.length}</span></div>
    <div className="todos">{beat.todos!.map((item, index) => <div key={index} className={item.status}>{item.text}</div>)}</div></Step>
  return <Step tone="text"><div className="note-text">{beat.text!.slice(0, shown)}</div></Step>
})

/** 停在底部时跟着新内容滚动，手动往上翻就不抢。 */
function useFollow(smooth = false) {
  const height = useRef(0)
  const scroller = useRef<HTMLElement>(null)
  const follow = useRef(true)
  const lastTop = useRef(0)
  const [detached, setDetached] = useState(false)
  /** 用户上翻后停止追随，主动回到底部再恢复。 */
  const jump = () => {
    follow.current = true
    setDetached(false)
    const box = scroller.current
    if (box) box.scrollTop = lastTop.current = box.scrollHeight
  }
  const track = () => {
    const box = scroller.current
    if (!box) return
    const rest = box.scrollHeight - box.scrollTop - box.clientHeight
    if (box.scrollTop < lastTop.current - 1 && rest > 1) follow.current = false
    else if (box.scrollTop > lastTop.current + 1 && rest < 8) follow.current = true
    setDetached(!follow.current && rest > box.clientHeight / 4 && height.current > 0)
    lastTop.current = box.scrollTop
  }
  useLayoutEffect(() => {
    track()
    const box = scroller.current
    if (!follow.current || !box) return
    // 演示逐行出现时只在高度变化后滚动，避免计时器反复打断平滑滚动。
    if (smooth && height.current === box.scrollHeight) return
    const animate = smooth && height.current > 0 && box.scrollHeight > height.current && !matchMedia('(prefers-reduced-motion: reduce)').matches
    height.current = box.scrollHeight
    box.scrollTo({ top: box.scrollHeight, behavior: animate ? 'smooth' : 'instant' })
    lastTop.current = box.scrollTop
  })
  const resume = detached && <button type="button" className="resume" title="Jump to latest" onClick={jump}>↓</button>
  return { scroller, follow, lastTop, track, resume }
}

function useClaude() {
  const [claude, setClaude] = useState(lastClaude)
  useLayoutEffect(() => {
    claudeListeners.add(setClaude)
    setClaude(lastClaude)
    return () => { claudeListeners.delete(setClaude) }
  }, [])
  return claude
}

const claudeModes: Record<string, string> = { default: 'Manual', acceptEdits: 'Accept edits', plan: 'Plan', auto: 'Auto' }
const effortNames: Record<string, string> = { low: 'Low', medium: 'Medium', high: 'High', xhigh: 'Extra high', max: 'Max' }

function duration(seconds: number) {
  return seconds < 60 ? `${seconds}s` : `${Math.floor(seconds / 60)}m ${seconds % 60}s`
}

/** 复制按钮保留键盘焦点，JCEF 无剪贴板权限时使用本地桥。 */
function CopyText({ text, label = 'Copy message' }: { text: string; label?: string }) {
  const [copied, setCopied] = useState(false)
  useEffect(() => {
    if (!copied) return
    const timer = setTimeout(() => setCopied(false), 1600)
    return () => clearTimeout(timer)
  }, [copied])
  const copy = async () => {
    try {
      if (page === 'development') await navigator.clipboard.writeText(text)
      else send({ type: 'agentCopy', value: text })
      setCopied(true)
    } catch { setCopied(false) }
  }
  return <button type="button" className="copy-text" title={label} aria-label={label} onClick={copy}>
    {copied ? '✓' : <Glyph name="copy" />}{label === 'Copy code' && (copied ? ' Copied' : ' Copy')}
  </button>
}

/** 语言由围栏指定，只让高亮库生成转义后的标记，未知语言退回纯文本。 */
const CodeBlock = React.memo(function CodeBlock({ language, text }: { language: string; text: string }) {
  const html = useMemo(() => language && hljs.getLanguage(language) && text.length <= 24000
    ? hljs.highlight(text, { language, ignoreIllegals: true }).value : '', [text, language])
  return <div className="snippet"><div className="snippet-head">{language || 'text'}<CopyText text={text} label="Copy code" /></div>
    <pre>{html ? <code dangerouslySetInnerHTML={{ __html: html }} /> : <code>{text}</code>}</pre></div>
})

/** 只在用户点击时打开项目内文件，外部链接可复制，禁止模型触发网络请求。 */
function openSource(path: string, cx: boolean) {
  if (cx) codexAction('File', path)
  else send({ type: 'claudeFile', value: path })
}

/** 两个聊天面板共用 GitHub 风格 Markdown，阅读器的原文保持原样。 */
const Prose = React.memo(function Prose({ text, cx = false }: { text: string; cx?: boolean }) {
  return <div className="prose"><Markdown remarkPlugins={[remarkGfm]} skipHtml components={{
    pre({ children }) {
      const code = React.Children.toArray(children)[0]
      if (!React.isValidElement<{ className?: string; children?: string }>(code)) return <pre>{children}</pre>
      return <CodeBlock language={code.props.className?.replace(/^language-/, '') || ''} text={String(code.props.children ?? '').replace(/\n$/, '')} />
    },
    table: ({ children }) => <div className="md-table"><table>{children}</table></div>,
    img: ({ alt }) => <span className="attachment"><Glyph name="image" />{alt || 'Image'}</span>,
    a({ href, children }) {
      if (!href || href.startsWith('#')) return <>{children}</>
      if (/^[a-z]+:|^\/\//i.test(href)) return <span className="web-reference">{children} <small>({href})</small><CopyText label="Copy URL" text={href} /></span>
      let path = href
      try { path = decodeURIComponent(href) } catch { /* 保留原始文件名。 */ }
      return <button type="button" className="source-link" title={path} onClick={() => openSource(path, cx)}>{children}</button>
    },
  }}>{text}</Markdown></div>
})

/** 展开时才构造逐行节点，避免流式消息反复渲染长 diff。 */
function ChangeCard({ file, diff, cx, pending = false }: { file: string; diff: string; cx: boolean; pending?: boolean }) {
  const [open, setOpen] = useState(pending)
  const lines = useMemo(() => {
    const rows = diff.split('\n')
    // 只去掉补丁头，保留正文恰好以 --- 或 +++ 开头的代码行。
    const first = rows.findIndex(line => line.startsWith('@@'))
    return first >= 0 ? rows.slice(first) : rows
  }, [diff])
  const added = lines.filter(line => line.startsWith('+')).length
  const removed = lines.filter(line => line.startsWith('-')).length
  return <div className="change-card">
    <div className="change-head"><button type="button" aria-expanded={open} onClick={() => setOpen(!open)} title={file}>
      <Glyph name="next" /><Glyph name="file" /><span>{file || 'Changes'}</span>
      <b className="cx-add">+{added}</b><b className="cx-remove">−{removed}</b>
    </button>
    {file && <button type="button" title="Open in GoLand" onClick={() => openSource(file, cx)}>↗</button>}</div>
    {open && <><pre className="patch">{lines.map((line, i) => <div key={i} className={line.startsWith('+') ? 'cx-add' : line.startsWith('-') ? 'cx-remove' : line.startsWith('@@') ? 'hunk' : ''}>{line || ' '}</div>)}</pre>
      <div className="change-actions"><CopyText text={diff} label="Copy diff" />
        <button type="button" onClick={() => send({ type: 'agentDiff', value: diff, note: file, keys: [cx ? 'codex' : 'claude'] })}>Compare in GoLand</button>
      </div></>}
  </div>
}

/** 汇总 diff 按文件分开，单次工具调用则保留服务返回的文件名。 */
const Review = React.memo(function Review({ text, target = '', cx = false, pending = false }: { text: string; target?: string; cx?: boolean; pending?: boolean }) {
  return <div className="change-set">{text.split(/(?=^diff --git )/m).filter(Boolean).map((diff, i) => {
    const file = diff.match(/^\+\+\+ b\/(.+)$/m)?.[1] || diff.match(/^--- a\/(.+)$/m)?.[1] || target
    return <ChangeCard key={i + file} file={file} diff={diff} cx={cx} pending={pending} />
  })}</div>
})

/** 计划批注引用用户在方案中选中的文字，拒绝后由模型继续修改。 */
function PlanReview({ text, accept, revise, locked, cx = false }: { cx?: boolean; text: string; accept: () => void; revise: (feedback: string) => void; locked?: boolean }) {
  const [quote, setQuote] = useState('')
  const [feedback, setFeedback] = useState('')
  return <div className="plan-review">
    <strong>Review plan</strong><small>Select text to comment on a step</small>
    <div className="plan-body" onMouseUp={e => {
      const selection = window.getSelection()
      if (selection?.anchorNode && e.currentTarget.contains(selection.anchorNode) && selection.toString().trim()) setQuote(selection.toString().trim().slice(0, 2000))
    }}><Prose text={text} cx={cx} /></div>
    {quote && <button className="quote" title="Remove selection" onClick={() => setQuote('')}>“{quote}” ×</button>}
    <textarea rows={2} placeholder="Tell the agent what to change…" value={feedback} maxLength={4000} onChange={e => setFeedback(e.target.value)} />
    <div className="ask-actions">
      <button className="primary" disabled={locked || !!feedback.trim()} onClick={accept}>Accept plan</button>
      <button className="outline" disabled={locked} onClick={() => revise((quote ? 'Regarding “' + quote + '”:\n' : '') + (feedback.trim() || 'Keep planning. Do not implement yet.'))}>
        {feedback.trim() ? 'Send feedback' : 'Keep planning'}</button>
    </div>
  </div>
}

/** 消息历史仅显示附件数量，避免把图片重复传入界面。 */
function UserText({ item }: { item: ClaudeItem }) {
  return <>{!!item.attachments && <div className="attachment"><Glyph name="image" />{item.attachments} image{item.attachments === 1 ? '' : 's'}</div>}{item.text}</>
}

/** Claude 时间线只展开用户点选的工具，编辑记录单独展示。 */
const ClaudeRow = React.memo(function ClaudeRow({ item }: { item: ClaudeItem }) {
  if (item.kind === 'user') return <div className="user-message spaced"><UserText item={item} /><CopyText text={item.text} /></div>
  if (item.kind === 'text') return item.text ? <Step tone="text"><Prose text={item.text} /><CopyText text={item.text} /></Step> : null
  const edit = ['Edit', 'Write', 'MultiEdit'].includes(item.name) && /^[+-] /m.test(item.text)
  return <Step tone={item.running ? 'busy' : item.error ? 'failed' : 'done'}>
    {edit ? <><span className="edit-label">{item.error ? 'Failed' : item.running ? 'Editing' : 'Edited'}</span><Review text={item.text} target={item.target} /></> :
      <details className="agent-tool"><summary className="tool-summary"><span>{item.name}</span><code>{item.target}</code><Glyph name="next" /></summary>
        <pre className="cx-code">{item.text || item.target}</pre></details>}
  </Step>
})

/** 等用户决定：允许或拒绝操作，或回答 Claude 的提问。 */
function AskCard({ ask, codexMode = false }: { ask: ClaudeAsk; codexMode?: boolean }) {
  const [picked, setPicked] = useState<Record<string, string[]>>({})
  const [other, setOther] = useState<Record<string, string>>({})
  const reply = (allow: boolean, answers?: Record<string, string>, feedback?: string) => send({ type: codexMode ? 'codexAnswer' : 'claudeAnswer', note: codexMode ? codex.thread : undefined, value: JSON.stringify({ id: ask.id, allow, answers, feedback }) })
  const answerOf = (question: string) => other[question]?.trim() || (picked[question] ?? []).join(', ')
  if (!codexMode && ask.tool === 'ExitPlanMode') return <div className="ask-card">
    <PlanReview text={ask.detail} accept={() => reply(true)} revise={feedback => reply(false, undefined, feedback)} />
  </div>
  const edit = !codexMode && ['Edit', 'Write'].includes(ask.tool) && /^[+-] /m.test(ask.detail)
  if (!ask.questions.length) return <div className="ask-card">
    <div className="tool"><b>Allow {ask.tool}?</b></div>
    {ask.files?.map(({ path, diff }, i) => <ChangeCard key={i + path} file={path} diff={diff} cx pending />)}
    {edit ? <Review text={ask.detail.slice(ask.detail.indexOf('\n') + 1)} target={ask.detail.split('\n')[0]} pending /> :
      ask.detail && <pre className="output code wrap">{ask.detail}</pre>}
    <div className="ask-actions"><button type="button" className="primary" onClick={() => reply(true)}>Allow once</button>
      <button type="button" className="outline" onClick={() => reply(false)}>Deny</button></div>
  </div>
  return <div className="ask-card">
    {ask.questions.map(({ question, multi, options }) => <div key={question} className="ask-question"><b>{question}</b>
      {options.map(({ label, description }) => {
        const chosen = (picked[question] ?? []).includes(label)
        return <button type="button" key={label} className="ask-option" aria-pressed={chosen} onClick={() => {
          setOther(old => ({ ...old, [question]: '' }))
          setPicked(old => ({ ...old, [question]: multi ? chosen ? old[question].filter(item => item !== label) : [...(old[question] ?? []), label] : [label] }))
        }}>{label}<small>{description}</small></button>
      })}
      <input placeholder="Other…" aria-label="Other" value={other[question] ?? ''} maxLength={2000} onChange={event => setOther(old => ({ ...old, [question]: event.target.value }))} />
    </div>)}
    <div className="ask-actions"><button type="button" className="primary" disabled={ask.questions.some(({ question }) => !answerOf(question))}
      onClick={() => reply(true, Object.fromEntries(ask.questions.map(({ question }) => [question, answerOf(question)])))}>Submit</button>
      <button type="button" className="outline" onClick={() => reply(false)}>Skip</button></div>
  </div>
}

function ClaudeSessions({ claude, pick }: { claude: ClaudeState; pick?: () => void }) {
  return <>{claude.sessions.map(item => <button type="button" key={item.id} className="history-row" aria-current={item.id === claude.session || undefined}
    onClick={() => { send({ type: 'claudeSelect', value: item.id }); pick?.() }}>
    <strong>{item.title}</strong><span>{new Date(item.time).toLocaleString()}{item.status === 'busy' ? ' · running in Claude app' : item.status ? ' · open in Claude app' : ''}</span></button>)}</>
}

/** 截图只在面板内做缩放和预览，发送前可以逐张移除。与 JCEF 的消息预算一致。 */
function useScreenshots(session: string, accepted?: string) {
  const [images, setImages] = useState<string[]>([])
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(false)
  const chooser = useRef<HTMLInputElement>(null)
  const generation = useRef(0)
  const owner = useRef({ session, accepted })
  useLayoutEffect(() => {
    // Activity 从隐藏恢复也会重新执行 effect，同一会话的草稿附件要保留。
    if (owner.current.session === session && owner.current.accepted === accepted) return
    owner.current = { session, accepted }
    generation.current++
    setImages([]); setLoading(false); setError('')
  }, [session, accepted])
  /** 重新编码为标准图片，避免把原文件的附加信息带给模型。 */
  const add = async (files: File[]) => {
    if (loading || !files.length) return
    if (images.length + files.length > 4) return setError('Up to four images per message.')
    const revision = generation.current
    setLoading(true); setError('')
    try {
      const next = [...images]
      for (const file of files) {
        const bitmap = await createImageBitmap(file)
        try {
          const canvas = document.createElement('canvas')
          const scale = Math.min(1, 2048 / Math.max(bitmap.width, bitmap.height))
          canvas.width = Math.max(1, Math.round(bitmap.width * scale))
          canvas.height = Math.max(1, Math.round(bitmap.height * scale))
          const ctx = canvas.getContext('2d')!
          ctx.fillStyle = 'white'; ctx.fillRect(0, 0, canvas.width, canvas.height)
          ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
          next.push(canvas.toDataURL('image/jpeg', .92))
        } finally { bitmap.close() }
      }
      if (generation.current !== revision) return
      if (next.reduce((n, data) => n + data.length, 0) > 4 * 1024 * 1024) setError('Images too large. Crop the screenshot or attach fewer images.')
      else setImages(next)
    } catch { if (generation.current === revision) setError('Cannot read this image.') }
    finally { if (generation.current === revision) setLoading(false) }
  }
  const paste = (e: React.ClipboardEvent) => {
    const files = Array.from(e.clipboardData.files).filter(f => f.type.startsWith('image/'))
    if (files.length) { e.preventDefault(); void add(files) }
  }
  const preview = <>
    <input hidden ref={chooser} type="file" accept="image/png,image/jpeg,image/webp" multiple onChange={e => {
      void add(Array.from(e.currentTarget.files ?? [])); e.currentTarget.value = ''
    }} />
    {images.length > 0 && <div className="screenshots">{images.map((url, index) =>
      <button type="button" key={index} disabled={loading} title="Remove image" onClick={() => { setImages(images.filter((_, i) => i !== index)); setError('') }}>
        <img alt={'Screenshot ' + (index + 1)} src={url} /><span>×</span>
      </button>)}</div>}
    {(error || loading) && <small role="status">{error || 'Preparing image…'}</small>}
  </>
  return { images, paste, preview, loading, pick: () => chooser.current?.click() }
}

// 切换面板保留草稿，进程接收成功后才清空。
let claudeDraft = ''
let pendingClaude: { ticket: string; text: string } | undefined

/** 真正的 Claude 输入框：/ 选命令和 skill，@ 引用文件。 */
function ClaudeComposer({ claude, leave }: { claude: ClaudeState; leave: () => void }) {
  const [input, setInput] = useState(claudeDraft)
  const [index, setIndex] = useState(0)
  const [dismissed, setDismissed] = useState(false)
  const composing = useRef(false)
  const box = useRef<HTMLTextAreaElement>(null)
  const file = useWork()?.file
  const shots = useScreenshots(claude.session, claude.accepted)
  const blocked = shots.loading || claude.live === 'busy' || !!claude.ask || !!claude.sending
  const hasInput = !!input.trim() || shots.images.length > 0
  const prompt = input.trim() + (claude.context ? '\n\nEditor context:\n' + claude.context : '')
  useEffect(() => {
    if (!pendingClaude || pendingClaude.ticket !== claude.accepted) return
    const unchanged = claudeDraft === pendingClaude.text
    pendingClaude = undefined
    if (unchanged) { claudeDraft = ''; setInput(''); if (claude.jump) leave() }
  }, [claude.accepted])
  const slash = input.match(/^\/(\S*)$/)
  // 点命令按钮时只打开候选列表，选定命令后再把它放到已有草稿前面。
  const insertCommand = (name: string) => {
    write(`/${name} ${slash ? '' : input}`)
    setDismissed(true)
    box.current?.focus()
  }
  const mention = input.match(/(?:^|\s)@(\S*)$/)
  const term = mention?.[1]
  useEffect(() => {
    if (term === undefined) return
    const timer = window.setTimeout(() => send({ type: 'claudeFiles', value: term }), 150)
    return () => window.clearTimeout(timer)
  }, [term])
  const write = (value: string) => {
    claudeDraft = value
    setInput(value)
    setIndex(0)
    setDismissed(false)
  }
  const needle = slash?.[1].toLowerCase() ?? ''
  const found = slash ? claude.commands.filter(command => command.name.toLowerCase().includes(needle))
    .sort((left, right) => Number(right.name.toLowerCase().startsWith(needle)) - Number(left.name.toLowerCase().startsWith(needle))) : []
  const options = slash ? found.map(command => ({ name: `/${command.name}`, description: command.description }))
    : mention ? claude.files.map(path => ({ name: path, description: '' })) : []
  const open = !dismissed && options.length > 0
  const choose = (name: string) => {
    write(slash ? `${name} ` : input.slice(0, input.length - term!.length) + `${name} `)
    setDismissed(true)
    box.current?.focus()
  }
  useEffect(() => { document.getElementById(`claude-option-${index}`)?.scrollIntoView({ block: 'nearest' }) }, [index])
  const submit = () => {
    if (blocked || !hasInput || composing.current || prompt.length > 20000) return
    const ticket = crypto.randomUUID()
    pendingClaude = { ticket, text: input }
    send({ type: 'claudeSend', note: claude.session, value: prompt, images: shots.images, keys: [ticket] })
  }
  const permission = claude.mode === 'manual' ? 'default' : claude.mode
  const model = claude.models.find(item => item.value === claude.model) ?? claude.models[0]
  const configure = (key: string, value: string) => send({ type: 'claudeConfig', value: `${key}=${value}` })
  const running = claude.busy && claude.live !== 'busy'
  return <footer className="composer-area">
    {claude.ask && <AskCard key={claude.ask.id} ask={claude.ask} />}
    {claude.notice && <div className="cx-alert" role="status">{claude.notice}</div>}
    <div className="composer">
    {shots.preview}
    {prompt.length > 20000 && <small role="alert">Shorten your message or remove the selection.</small>}
    {claude.context && <div className="cx-chips"><button title={claude.context} onClick={() => send({ type: 'claudeContext', value: 'remove' })}>{claude.context.split('\n')[0]} ×</button></div>}
    {open && <div className="commands" role="listbox" aria-label="Suggestions">{options.map((option, row) => <button type="button" key={option.name} id={`claude-option-${row}`}
      role="option" aria-selected={row === index} onMouseDown={event => event.preventDefault()} onClick={() => choose(option.name)}>
      <code>{option.name}</code><span>{option.description}</span></button>)}</div>}
    <textarea ref={box} rows={1} maxLength={20000} autoFocus aria-label="Message Claude" value={input} onPaste={shots.paste}
      placeholder={claude.ask ? 'Waiting for your decision…' : claude.live === 'busy' ? 'Waiting for the Claude app…' : claude.busy ? 'Queue another message…' : 'Ask Claude to edit…'}
      onCompositionStart={() => { composing.current = true }} onCompositionEnd={() => { composing.current = false }}
      onChange={event => write(event.target.value)}
      onKeyDown={event => {
        if (composing.current || event.nativeEvent.isComposing || event.keyCode === 229) return
        if (open && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
          event.preventDefault()
          setIndex((index + (event.key === 'ArrowDown' ? 1 : -1) + options.length) % options.length)
        } else if (open && event.key === 'Escape') {
          event.preventDefault()
          event.stopPropagation()
          setDismissed(true)
        } else if (open && (event.key === 'Tab' || event.key === 'Enter' && !event.shiftKey)) {
          event.preventDefault()
          choose(options[index].name)
        } else if (event.key === 'Enter' && !event.shiftKey) {
          event.preventDefault()
          submit()
        }
      }} />
    <div className="composer-controls">
      <Menu label={<Glyph name="plus" />} title="Add" className="compact-menu">
        <MenuItem onClick={shots.pick}>Attach image</MenuItem>
        <MenuItem onClick={() => send({ type: 'claudeContext' })}>Add active file or selection</MenuItem>
        <MenuItem onClick={() => { write(`${input}${input && !input.endsWith(' ') ? ' ' : ''}@`); box.current?.focus() }}>Mention a file</MenuItem>
      </Menu>
      <Menu label={<Glyph name="slash" />} title="Skills and commands" className="command-menu">
        {!claude.commands.length && <div className="menu-label">No commands available</div>}
        {claude.commands.map(command => <MenuItem key={command.name} onClick={() => insertCommand(command.name)}>
          <span>/{command.name}<small>{command.description}</small></span></MenuItem>)}
      </Menu>
      <Menu className="permission" label={<><Glyph name="shield" /><span>{claudeModes[permission] ?? (permission || 'Mode')}</span></>} title="Permission mode">
        {Object.entries(claudeModes).map(([value, name]) => <MenuItem key={value} selected={permission === value} onClick={() => configure('mode', value)}>{name}</MenuItem>)}
      </Menu>
      <Menu className="claude-model" label={<span className="model-label">{model ? `${model.name.replace(/ \(.*\)/, '')}${claude.effort ? ` · ${effortNames[claude.effort]}` : ''}` : 'Model'}</span>} title="Model and effort">
        <div className="menu-label">Model</div>
        {claude.models.map(item => <MenuItem key={item.value} selected={item === model} onClick={() => configure('model', item.value)}><span>{item.name}<small>{item.description}</small></span></MenuItem>)}
        <div className="menu-label">Effort</div>
        {(model?.efforts ?? []).map(value => <MenuItem key={value} selected={claude.effort === value} onClick={() => configure('effort', value)}>{effortNames[value] ?? value}</MenuItem>)}
      </Menu>
      {file && <button type="button" className="file-chip" title="Mention this file" onClick={() => { write(`${input}${input && !input.endsWith(' ') ? ' ' : ''}@${file} `); box.current?.focus() }}><Glyph name="file" />{file}</button>}
      <div className="submit-box">
        {running && <button type="button" className="icon submit" aria-label="Stop" onClick={() => send({ type: 'claudeStop' })}><Glyph name="stop" /></button>}
        {(!running || hasInput) && <button type="button" className="icon submit" aria-label="Send" disabled={blocked || !hasInput || prompt.length > 20000} onClick={submit}><Glyph name="send" /></button>}
      </div>
    </div></div></footer>
}

/** 真实的 Claude 对话，盖在阅读界面上面，阅读位置不受影响。 */
function ClaudeScreen({ leave, nav }: Navigation & { leave: () => void }) {
  const claude = useClaude()
  const { scroller, track, follow, resume } = useFollow()
  const [history, setHistory] = useState(false)
  const seconds = useSeconds(claude.busy ? claude.since : undefined)
  useEffect(() => { send({ type: 'claudeOpen' }) }, [])
  useEffect(() => { if (claude.outcome === 'done') send({ type: 'claudeSeen' }) }, [claude.outcome])
  useEffect(() => { send({ type: 'repaint' }) }, [claude.items.length, claude.ask?.id, claude.session, history])
  const previousSession = useRef(claude.session)
  useLayoutEffect(() => {
    if (previousSession.current !== claude.session) follow.current = true
    previousSession.current = claude.session
  }, [claude.session])
  return <div className="cover-screen app agent cc">
    <header className="masthead">{nav}<div className="brand">
      <span className="session-title"><span>{claude.title || 'Claude Code'}</span></span>
    </div><div className="head-actions">
      <button type="button" className="icon" title="New chat" aria-label="New chat" onClick={() => send({ type: 'claudeNew' })}><Glyph name="plus" /></button>
      <button type="button" className="icon" title="Sessions" aria-label="Sessions" onClick={() => { send({ type: 'claudeOpen' }); setHistory(true) }}><Glyph name="history" /></button>
      <Menu label={<Glyph name="more" />} title="More" className="header-menu">
        <MenuItem disabled={!claude.session} onClick={() => send({ type: 'claudeApp' })}>Open in Claude app</MenuItem>
        <MenuItem selected={claude.jump} onClick={() => send({ type: 'claudeConfig', value: `jump=${!claude.jump}` })}>Return to reader after sending</MenuItem>
        <MenuItem onClick={() => send({ type: 'settings' })}>Settings</MenuItem>
      </Menu>
    </div></header>
    <main className="scroll reader" ref={scroller} onScroll={track}><div className="reader-flow">
      {claude.live && claude.items.length > 0 && <div className="live-note">{claude.live === 'busy' ? 'Running in the Claude app. Following along.' : 'Open in the Claude app. Sending from here continues in a copy.'}</div>}
      {!claude.items.length && !claude.session && <div className="claude-home">
        <div className="claude-wordmark"><Spark still />Claude Code</div>
        <div className="claude-welcome">
          <Spark still />
          <span>What to do first? Ask about this codebase or we can start writing code.</span>
          {!!claude.sessions.length && <button className="text-button" onClick={() => setHistory(true)}>Recent sessions</button>}
        </div>
      </div>}
      <div className="timeline">
        {claude.items.map(item => <ClaudeRow key={item.id} item={item} />)}
        {!claude.ask && claude.busy && <div role="status" className="working"><Spark /><span>Working…</span><small>{duration(Math.max(0, seconds))}</small></div>}
      </div>

    </div></main>
    <div className="agent-bottom">{resume}<ClaudeComposer claude={claude} leave={leave} /></div>
    {history && <SessionDialog claude={claude} close={() => setHistory(false)} />}
  </div>
}

function SessionDialog({ claude, close }: { claude: ClaudeState; close: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null)
  useLayoutEffect(() => { dialog.current?.showModal() }, [])
  return <dialog className="history" ref={dialog} aria-label="Sessions" onCancel={event => { event.preventDefault(); close() }}>
    <div className="history-head"><h2>Sessions</h2><IconButton mark="×" label="Close" onClick={close} /></div>
    <div className="history-items"><ClaudeSessions claude={claude} pick={close} /></div>
  </dialog>
}

/** 老板键画面：用已打开的真实文件持续播放一段工作会话，盖在阅读界面上面。 */
function Cover({ close, nav }: Navigation & { close: () => void }) {
  const panel = useRef<HTMLDivElement>(null)
  const { scroller, follow, lastTop, track } = useFollow(true)
  const [paused, setPaused] = useState(false)
  const [current] = useState(openSession)
  const [, refresh] = useState(0)
  const work = useWork()
  useLayoutEffect(() => {
    const previous = document.activeElement as HTMLElement | null
    panel.current?.focus({ preventScroll: true })
    return () => previous?.focus?.({ preventScroll: true })
  }, [])
  useEffect(() => {
    if (paused) return
    let before = Date.now()
    const timer = window.setInterval(() => {
      const now = Date.now()
      // 面板被隐藏后再显示时，不把中间的时间一次补完
      const delta = Math.min(now - before, 500)
      before = now
      current.seen = now
      // 用户长时间翻看前文时暂停追加，避免无限积累节点。
      if (!follow.current && current.beats.length >= MAX_BEATS) return
      current.elapsed += delta
      const beat = current.beats[current.beats.length - 1]
      const shown = beatShown(beat, current.clock)
      current.clock += delta
      current.tokens += Math.max(0, beatShown(beat, current.clock) - Math.max(0, shown)) * (beat.kind === 'text' ? 1 : 9)
      if (current.clock >= beat.wait + beatSize(beat) * beat.pace + beat.rest) {
        nextBeat(current)
        // 往上翻看时不删旧步骤，避免内容跳动
        if (follow.current && current.beats.length > MAX_BEATS) {
          current.beats = current.beats.slice(-MAX_BEATS)
          // 删掉旧步骤会让滚动位置变小，不能当成手动上翻
          lastTop.current = 0
        }
        send({ type: 'repaint' })
      }
      refresh(value => value + 1)
    }, COVER_TICK)
    return () => window.clearInterval(timer)
  }, [current, paused])
  const seconds = Math.floor(current.elapsed / 1000)
  const tokens = current.tokens < 1000 ? `${current.tokens}` : `${(current.tokens / 1000).toFixed(1)}k`
  const active = current.beats[current.beats.length - 1]
  return <div className="cover-screen app agent cc" ref={panel} tabIndex={-1}>
    <header className="masthead">{nav}<div className="brand">
      <span className="session-title"><Glyph name="code" /><span>{work ? 'Review ' + work.file : 'Review plan'}</span></span>
    </div><div className="head-actions"><button className="icon" title="Back to reader (Esc)" onClick={close}><Glyph name="back" /></button></div></header>
    <main className="scroll reader" ref={scroller} onScroll={track}><div className="reader-flow">
      <div className="user-message">帮我过一下当前打开的代码，梳理调用关系和异常分支，再列出需要补的边界用例。</div>
      <div className="timeline">
        {current.beats.map(beat => <BeatRow key={beat.id} beat={beat} shown={beat === active ? beatShown(beat, current.clock) : beatSize(beat)} />)}
        <div role="status" className="working"><Spark still={paused} /><span>{paused ? 'Paused' : (active.name || stages[active.kind]) + '…'}</span><small>{duration(seconds)} · ↓ {tokens} tokens</small></div>
      </div>
    </div></main>
    <footer className="composer-area"><div className="composer"><div className="fake-input">Ask Claude to edit…</div>
      <div className="composer-controls"><span className="fake-control"><Glyph name="plus" /></span>
        <span className="fake-control"><Glyph name="slash" /></span>
        <span className="fake-control permission"><Glyph name="shield" /><span>Edit automatically</span></span>
        {work && <span className="file-chip"><Glyph name="file" />{work.file}</span>}
        <div className="submit-box"><button className="icon submit" title={paused ? 'Resume' : 'Pause'} onClick={() => setPaused(!paused)}>
          <Glyph name={paused ? 'send' : 'stop'} /></button></div></div></div></footer>
  </div>
}

function HistoryDialog({ state, act, close }: { state: State; act: Send; close: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null)
  useLayoutEffect(() => { dialog.current?.showModal() }, [])
  return <dialog className="history" ref={dialog} aria-labelledby="history-title" onCancel={event => {
    event.preventDefault(); close()
  }}>
    <div className="history-head"><h2 id="history-title">{state.disguise ? 'History' : '浏览历史'}</h2><IconButton mark="×" label={state.disguise ? 'Close' : '关闭历史'} onClick={close} /></div>
    <div className="history-items">
      {!state.history.length && <div className="empty">{state.disguise ? 'No history' : '还没有浏览记录'}</div>}
      {state.history.map(entry => <button type="button" key={entry.id} className="history-row"
        onClick={() => { act('restore', { number: entry.id }); close() }}>
        <strong>{state.disguise && entry.kind !== 'SEARCH' ? (entry.kind === 'SAVED' ? 'Starred' : 'Recent') : kindLabel(entry.kind, entry.query)}</strong>
        <span>{state.disguise ? `${new Date(entry.time).toLocaleString()} · ${entry.visited}/${entry.count}`
          : `小红书 · ${new Date(entry.time).toLocaleString()} · ${entry.count} 篇 · 已读 ${entry.visited}`}</span>
      </button>)}
    </div>
    <div className="history-foot"><button type="button" className="text-button" onClick={() => act('clearHistory')}>{state.disguise ? 'Clear history' : '清除旧会话'}</button></div>
  </dialog>
}


type CodexState = {
  project: string; thread: string; title: string; ready: boolean; busy: boolean; external: boolean; externalRunning: boolean; loading: boolean; sending: boolean
  outcome: string; since: number; notice: string; accepted: string; diff: string; plan: string; usage: string; ask: ClaudeAsk | null
  model: string; effort: string; defaultModel: string; defaultEffort: string; efforts: Record<string, string>; models: ClaudeModel[]
  older: boolean; more: boolean; sessions: ClaudeSession[]; items: ClaudeItem[]; files: string[]; context: string
  skills: {name: string; description: string}[]; queued: {name: string; description: string}[]
}
type CodexUpdate = Partial<CodexState> & { reset: boolean; updates: ClaudeItem[] }
let codex: CodexState = {
  project: '', thread: '', title: '', ready: false, busy: false, external: false, externalRunning: false, loading: false, sending: false,
  outcome: '', since: 0, notice: '', accepted: '', diff: '', plan: '', usage: '', ask: null,
  model: '', effort: '', defaultModel: '', defaultEffort: '', efforts: {}, models: [],
  older: false, more: false, sessions: [], items: [], files: [], context: '', skills: [], queued: [],
}
const codexListeners = new Set<() => void>()
const codexRows = new Map<string, ClaudeItem>()
const drafts = new Map<string, string>()
let submitted: { thread: string; text: string } | undefined

/** 后端确认接收后才清草稿，换会话、审批或失败时都保留输入。 */
window.codefishCodex = ({ reset, updates, ...patch }) => {
  if (reset) codexRows.clear()
  updates.forEach(item => codexRows.set(item.id, item))
  if (patch.accepted && patch.accepted !== codex.accepted && submitted) {
    if (drafts.get(submitted.thread) === submitted.text) drafts.delete(submitted.thread)
    submitted = undefined
  }
  codex = { ...codex, ...patch, items: reset || updates.length ? Array.from(codexRows.values()) : codex.items }
  codexListeners.forEach(listener => listener())
}

/** 操作绑定当前会话，避免切换时把输入发给别的任务。 */
function codexAction(type: string, value = '', keys: string[] = [], images: string[] = []) {
  send({ type: 'codex' + type, note: codex.thread, value, keys, images })
}

/** 订阅项目服务推送。 */
function subscribeCodex(listener: () => void) {
  codexListeners.add(listener)
  return () => { codexListeners.delete(listener) }
}

/** 终端提示符图标。 */
function CodexMark() {
  return <svg viewBox="0 0 24 24" className="cx-mark" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <path d="M8.2 3.3h7.6c3.8 0 5.5 2.7 6.2 7.2.7 4.8-.3 9.5-4.6 9.5-2.3 0-3.6-1.1-5.4-1.1S8.9 20 6.6 20C2.3 20 1.3 15.3 2 10.5c.7-4.5 2.4-7.2 6.2-7.2Z" />
    <path d="m7 8 3.3 3L7 14m5.8 0h4" />
  </svg>
}

/** 将连续工具调用收成一组，运行中的那条始终可见。 */
function CodexTimeline({ items }: { items: ClaudeItem[] }) {
  const rows: React.ReactNode[] = []
  for (let i = 0; i < items.length;) {
    const item = items[i]
    if (item.kind !== 'tool' || item.running || item.name === 'Edited') {
      rows.push(<CodexRow key={item.id} item={item} />)
      i++
      continue
    }
    let end = i + 1
    while (end < items.length && items[end].kind === 'tool' && items[end].name !== 'Edited' && !items[end].running) end++
    const group = items.slice(i, end)
    const failures = group.filter(row => row.error)
    const children = group.map(row => <CodexRow key={row.id} item={row} />)
    if (group.length === 1) rows.push(children[0])
    else rows.push(<details key={'group-' + item.id} className="cx-group cx-tool">
      <summary><Glyph name="next" />{group.length} steps
        {failures.length > 0 && <span className="cx-remove">{failures.length} failed</span>}</summary>
      {children}
    </details>)
    i = end
  }
  return <>{rows}</>
}

/** 工具输出默认折叠，用户消息靠右，回答占整行。 */
const CodexRow = React.memo(function CodexRow({ item }: { item: ClaudeItem }) {
  if (item.kind === 'tool' && item.name === 'Edited' && item.files?.length) return <div className="file-group">
    <small>{item.error ? 'Failed' : item.running ? 'Editing' : 'Edited'} · {item.files.length} {item.files.length === 1 ? 'file' : 'files'}</small>
    {item.files.map(({ path, diff }, i) => <ChangeCard key={i + path} file={path} diff={diff} cx />)}
  </div>
  if (item.kind === 'tool') return <details className={'cx-tool' + (item.error ? ' failed' : '')}>
    <summary>{item.running && <i className="cx-pulse" />}<span>{item.name}</span><code>{item.target}</code><Glyph name="next" /></summary>
    <pre className="cx-code">{item.target}{'\n'}{item.text}</pre>
  </details>
  if (!item.text && !item.attachments) return null
  // 导入的历史可能带有客户端注入的前置提醒。保留原文供查看，复制消息时只取正文。
  if (item.kind === 'user') {
    const reminder = item.text.match(/^(?:<system-reminder>[\s\S]*?<\/system-reminder>\s*)+/)?.[0] ?? ''
    const text = item.text.slice(reminder.length)
    return <>
      {reminder && <details className="cx-tool"><summary>System context<Glyph name="next" /></summary><pre className="cx-code">{reminder.trim()}</pre></details>}
      {(text || !!item.attachments) && <div className="cx-message cx-user"><UserText item={{ ...item, text }} />{text && <CopyText text={text} />}</div>}
    </>
  }
  return <div className={'cx-message cx-' + item.kind}>
    <Prose text={item.text.replace(/<\/?proposed_plan>/g, '')} cx />
    <CopyText text={item.text} />
  </div>
})

// 侧栏首页只展示最近三条，完整会话列表仍按原来的方式分页。
const recentChatCount = 3

/** 最近会话显示相对时间，时间戳由本机客户端统一换算成毫秒。 */
function chatTime(time: number) {
  const minutes = Math.max(0, Math.floor((Date.now() - time) / 60000))
  const format = new Intl.RelativeTimeFormat(undefined, { numeric: 'auto' })
  if (minutes < 1) return format.format(0, 'second')
  if (minutes < 60) return format.format(-minutes, 'minute')
  if (minutes < 1440) return format.format(-Math.floor(minutes / 60), 'hour')
  return new Date(time).toLocaleDateString(undefined, { month: 'short', day: 'numeric' })
}

/** 当前项目本地会话，可搜索已加载的标题并继续翻页。 */
function CodexHistory({ state, close }: { state: CodexState; close?: () => void }) {
  const [term, setTerm] = useState('')
  const sessions = state.sessions.filter(t => t.title.toLowerCase().includes(term.toLowerCase()))
  return <div className="cx-history">
    {close && <input autoFocus placeholder="Search chats" value={term} onChange={e => setTerm(e.target.value)} />}
    {close && <div className="cx-section">Recent chats <button title="Refresh chats" className="icon" onClick={() => codexAction('Open')}><Glyph name="refresh" /></button></div>}
    {(close ? sessions : sessions.slice(0, recentChatCount)).map(t => <button key={t.id} className="cx-thread" aria-current={state.thread === t.id || undefined}
      title={t.title} disabled={state.busy || state.sending} onClick={() => { codexAction('Select', t.id); close?.() }}>
      {t.status && <span className="cx-open" title="Open in Codex">◦</span>}<span>{t.title}</span><small title={new Date(t.time).toLocaleString()}>{chatTime(t.time)}</small>
    </button>)}
    {close && state.ready && !sessions.length && <div className="menu-label">No matching chats</div>}
    {close && state.more && <button className="text-button" onClick={() => codexAction('More')}>Load more</button>}
  </div>
}

/** 输入框支持命令、技能、文件与选区。只有显式添加的上下文会随消息发出。 */
function CodexComposer({ state, history, proposal }: { state: CodexState; history: () => void; proposal: string }) {
  const [input, setInput] = useState(drafts.get(state.thread) ?? '')
  const [model, setModel] = useState('')
  const [effort, setEffort] = useState('')
  const [access, setAccess] = useState('')
  const [plan, setPlan] = useState(false)
  const [dismissed, setDismissed] = useState(false)
  const [index, setIndex] = useState(0)
  const box = useRef<HTMLTextAreaElement>(null)
  const active = state.models.find(m => m.value === (model || state.model || state.defaultModel))
  const level = effort || (!model && (state.effort || state.defaultEffort)) || state.efforts[active?.value ?? ''] || ''
  const busy = state.busy || state.external
  const shots = useScreenshots(state.thread, state.accepted)
  const hasInput = !!input.trim() || shots.images.length > 0
  const block = shots.loading || !state.ready || state.loading || state.sending || !!state.ask
  const token = !dismissed && input.match(/(?:^|\s)([@$][^\s]*|\/[^\s]*)$/)?.[1] || ''
  const needle = token.slice(1).toLowerCase()
  const commands = [
    { name: '/new', description: 'New chat' }, { name: '/history', description: 'Recent chats' },
    { name: '/plan', description: 'Toggle plan mode' }, { name: '/context', description: 'Add editor context' },
    { name: '/review', description: 'Review uncommitted changes' },
  ]
  const options = !token ? [] : token.startsWith('@') ? state.files.map(path => ({ name: '@' + path, description: '' }))
    : [...(token.startsWith('/') ? commands : []), ...state.skills.map(s => ({ ...s, name: '$' + s.name }))]
      .filter(s => s.name.toLowerCase().includes(needle)).slice(0, 16)
  useEffect(() => {
    if (!token.startsWith('@')) return
    const timer = setTimeout(() => codexAction('Files', token.slice(1)), 150)
    return () => clearTimeout(timer)
  }, [token])
  useEffect(() => { document.getElementById('cx-option-' + index)?.scrollIntoView({ block: 'nearest' }) }, [index])
  // Activity 恢复时会重挂 effect，只有会话真的变化才重置本轮设置。
  const draftThread = useRef(state.thread)
  useLayoutEffect(() => {
    if (draftThread.current === state.thread) return
    draftThread.current = state.thread
    setInput(drafts.get(state.thread) ?? '')
    setModel(''); setEffort(''); setAccess(''); setPlan(false)
  }, [state.thread])
  useEffect(() => { if (state.accepted) setInput(drafts.get(state.thread) ?? '') }, [state.accepted])
  /** 输入内容按会话暂存，收到接受回执才清除。 */
  const edit = (value: string) => {
    drafts.set(state.thread, value)
    setInput(value); setDismissed(false); setIndex(0)
  }
  /** 选择内置动作或插入文件、技能。 */
  const pick = (name: string) => {
    const before = input.slice(0, input.length - token.length)
    edit(before)
    if (name === '/new') codexAction('New')
    else if (name === '/history') history()
    else if (name === '/plan') setPlan(p => !p)
    else if (name === '/context') codexAction('Context')
    else if (name === '/review') edit(before + 'Review my uncommitted changes for bugs and regressions. ')
    else edit(before + name + ' ')
    box.current?.focus()
  }
  /** 外部会话不抢写。运行中可显式排队，本地还支持立即纠正。 */
  const submit = (steer = false) => {
    if (block || !hasInput) return
    if (options.length && options[index]) return pick(options[index].name)
    const prompt = input.trim() + (state.context ? '\n\nEditor context:\n' + state.context : '')
    if (prompt.length > 20000) return
    submitted = { thread: state.thread, text: input }
    codexAction('Send', prompt, [model || (effort ? active?.value ?? '' : ''), effort, plan ? 'plan' : 'default', access, busy ? steer ? 'steer' : 'queue' : 'start'], shots.images)
  }
  const tooLong = input.length + (state.context ? state.context.length + 18 : 0) > 20000
  /** 批准计划也沿用本次选择的权限、模型和推理强度；不捎带未发送的草稿。 */
  const review = (feedback?: string) => {
    if (block || busy || !proposal || state.context || shots.images.length) return
    submitted = undefined
    codexAction('Send', feedback || 'Implement the plan above.', [model || (effort ? active?.value ?? '' : ''), effort, feedback ? 'plan' : 'default', access, 'start'])
    setPlan(!!feedback)
  }
  return <footer className="cx-footer">
    {proposal && !busy && !state.ask && <div className="ask-card">
      <PlanReview cx text={proposal} locked={block || !!state.context || !!shots.images.length}
        accept={() => review()} revise={review} />
      {(state.context || shots.images.length > 0) && <small>Remove attachments to review this plan separately.</small>}
    </div>}
    {state.queued.map(q => <div className="cx-queue" key={q.name}><span>Queued · {q.description}</span>
      {!busy && <button disabled={block} onClick={() => codexAction('Send', q.name, ['', '', '', '', 'dequeue'])}>Run</button>}
      <button title="Remove from queue" onClick={() => codexAction('CancelQueue', q.name)}>×</button></div>)}
    {state.notice && <div role="status" className="cx-alert">{state.notice} <button onClick={() => codexAction('Open')}>Refresh</button></div>}
    {tooLong && <div className="cx-alert">Shorten your message or remove the selection.</div>}
    <div className="statusbar">
      <span title={state.project}><Glyph name="local" /> Local</span>
      {state.busy && hasInput ? <button disabled={block} onClick={() => submit(true)}>Steer</button> :
        state.usage && <span className="cx-usage" title={state.usage}>◔</span>}
    </div>
    <div className="composer">
      {shots.preview}
      {!!options.length && <div className="commands" role="listbox">{options.map((o, i) => <button type="button" role="option"
        id={'cx-option-' + i} key={o.name} aria-selected={index === i} onClick={() => pick(o.name)}><code>{o.name}</code><span>{o.description}</span></button>)}</div>}
      {(state.context || plan) && <div className="cx-chips">
        {plan && <button onClick={() => setPlan(false)}>Plan ×</button>}
        {state.context && <button title={state.context} onClick={() => codexAction('Context', 'remove')}>{state.context.split('\n')[0]} ×</button>}
      </div>}
      <textarea autoFocus ref={box} rows={2} maxLength={20000} value={input} aria-label="Message Codex" onPaste={shots.paste}
        placeholder={busy ? 'Queue a follow-up' : plan ? 'Describe what to plan' : 'Ask Codex anything, @ to add files'}
        onChange={e => edit(e.target.value)} onKeyDown={e => {
          if (e.nativeEvent.isComposing || e.keyCode === 229) return
          if (options.length) {
            if (e.key === 'Escape') { e.stopPropagation(); setDismissed(true); return }
            if (['ArrowUp', 'ArrowDown'].includes(e.key)) {
              e.preventDefault(); setIndex((index + (e.key === 'ArrowDown' ? 1 : -1) + options.length) % options.length); return
            }
            if (e.key === 'Tab' && options[index]) { e.preventDefault(); pick(options[index].name); return }
          }
          if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); submit(state.busy && (e.metaKey || e.ctrlKey)) }
        }} />
      <div className="composer-controls">
        <Menu title="Add context" label={<Glyph name="plus" />}>
          <MenuItem onClick={shots.pick}>Attach image</MenuItem>
          <MenuItem onClick={() => codexAction('Context')}>Add active file or selection</MenuItem>
          <MenuItem onClick={() => { edit(input + ' @'); box.current?.focus() }}>Mention file</MenuItem>
          <MenuItem onClick={() => { edit(input + ' $'); box.current?.focus() }}>Skills</MenuItem>
          <MenuItem disabled={busy} selected={plan} onClick={() => setPlan(!plan)}>Plan mode</MenuItem>
        </Menu>
        <Menu title="Permissions" className="permission" label={<><Glyph name="shield" /><span>{access || 'Default permissions'}</span></>}>
          {['', 'read-only', 'workspace-write'].map(a => <MenuItem key={a} selected={a === access} disabled={busy} onClick={() => setAccess(a)}>{a || 'Use Codex settings'}</MenuItem>)}
        </Menu>
        <Menu className="model" title="Model and reasoning" label={<><span className="model-label">{active?.name || state.model || 'Model'} {effortNames[level] || level || 'Auto'}</span></>}>
          <div className="menu-label">Model</div>
          {state.models.map(m => <MenuItem key={m.value} selected={m === active} disabled={busy} title={m.description}
            onClick={() => { setModel(m.value); setEffort(state.efforts[m.value] || '') }}>{m.name}</MenuItem>)}
          <div className="menu-label">Reasoning</div>
          {active?.efforts.map(v => <MenuItem key={v} selected={v === level} disabled={busy} onClick={() => setEffort(v)}>{effortNames[v] || v}</MenuItem>)}
        </Menu>
        <div className="submit-box">
          {state.busy && <button className="icon submit" title="Stop" onClick={() => codexAction('Stop')}><Glyph name="stop" /></button>}
          {(!state.busy || hasInput) && <button className="icon submit" title={busy ? 'Queue message' : 'Send'} disabled={block || tooLong || !hasInput} onClick={() => submit()}>
            <Glyph name={busy ? 'queue' : 'send'} /></button>}
        </div>
      </div>
    </div>
  </footer>
}

/** 独立的 Codex 工作区，阅读器保持挂载，切回时保留位置。 */
function CodexScreen({ nav }: Navigation) {
  const state = React.useSyncExternalStore(subscribeCodex, () => codex)
  const { scroller, track, follow, resume } = useFollow()
  const [history, setHistory] = useState(false)
  const [rename, setRename] = useState(false)
  const [name, setName] = useState('')
  const seconds = useSeconds(state.since)
  const oldHeight = useRef(0)
  // 仅最后一个明确的方案可以交给当前会话执行，普通进度清单不视为待批方案。
  const proposal = useMemo(() => {
    let index = state.items.length - 1
    while (index >= 0 && state.items[index].kind === 'tool') index--
    const last = state.items[index]
    if (last?.kind !== 'text') return ''
    return last.name === 'Plan' ? last.text : last.text.match(/<proposed_plan>([\s\S]*?)<\/proposed_plan>/)?.[1]?.trim() || ''
  }, [state.items])
  const [reviewing, setReviewing] = useState(false)
  const reviewThread = useRef(state.thread)
  useEffect(() => {
    if (reviewThread.current !== state.thread || !proposal || state.busy) setReviewing(false)
    reviewThread.current = state.thread
  }, [state.thread, proposal, state.busy])
  useEffect(() => { codexAction('Open') }, [])
  useEffect(() => {
    if (state.outcome) codexAction('Seen')
  }, [state.outcome])
  useEffect(() => { send({ type: 'repaint' }) }, [history, state.ask, state.thread, state.items.length])
  const previousThread = useRef<string | null>(null)
  useLayoutEffect(() => {
    if (previousThread.current === state.thread) return
    previousThread.current = state.thread
    oldHeight.current = 0
    follow.current = !!state.thread
    setRename(false)
  }, [state.thread])
  useLayoutEffect(() => {
    const el = scroller.current
    if (el && oldHeight.current && !state.loading) {
      el.scrollTop += el.scrollHeight - oldHeight.current
      oldHeight.current = 0
    }
  }, [state.items])
  return <div className="cover-screen app agent cx" onKeyDown={e => {
    if (e.key === 'Escape' && history) { setHistory(false); e.stopPropagation() }
    if ((e.metaKey || e.ctrlKey) && e.key === 'n' && !state.busy) { e.preventDefault(); codexAction('New') }
  }}>
    <header className="masthead">
      {nav}
      <div className="brand">
        {history && <button className="icon" onClick={() => setHistory(false)} title="Back"><Glyph name="back" /></button>}
        {rename ? <form onSubmit={e => { e.preventDefault(); codexAction('Rename', name); setRename(false) }}>
          <input autoFocus value={name} onChange={e => setName(e.target.value)} onBlur={() => setRename(false)} onKeyDown={e => {
            if (e.key === 'Escape') setRename(false)
          }} /></form> :
          <button className="session-title" title={state.title || 'Codex'} onClick={() => setHistory(!history)}>
            <span>{history || !state.thread ? 'Chats' : state.title || 'Codex'}</span>{state.thread && <Glyph name="down" />}</button>}
      </div>
      <div className="head-actions">
        <button className="icon" title="Chat history" onClick={() => { setHistory(!history); codexAction('Open') }}><Glyph name="history" /></button>
        <button className="icon" title="New chat" disabled={state.busy || state.sending} onClick={() => { setHistory(false); codexAction('New') }}><Glyph name="new" /></button>
        <Menu label={<Glyph name="more" />} title="More" className="header-menu">
          <MenuItem disabled={!state.thread} onClick={() => codexAction('App')}>Open in Codex</MenuItem>
          <MenuItem disabled={!state.thread} onClick={() => { setName(state.title); setRename(true) }}>Rename chat</MenuItem>
          <MenuItem onClick={() => codexAction('Open')}>Refresh</MenuItem>
        </Menu>
      </div>
    </header>
    <main className="scroll" ref={scroller} onScroll={track}>
      {!state.thread && !state.busy && <div className="cx-home">
        <CodexHistory state={state} />
        {(state.sessions.length > recentChatCount || state.more) && <button className="text-button" onClick={() => setHistory(true)}>
          View all ({state.sessions.length}{state.more ? '+' : ''})
        </button>}
        <CodexMark />
      </div>}
      {state.older && <button className="text-button" onClick={() => {
        oldHeight.current = scroller.current?.scrollHeight || 0
        follow.current = false
        codexAction('Older')
      }}>Load earlier messages</button>}
      {!state.ready && !state.notice && <div className="cx-working">Connecting to local Codex…</div>}
      {state.loading && <div className="cx-working">Loading chat…</div>}
      <CodexTimeline items={state.items} />
      {state.plan && <details open className="cx-tool"><summary>Plan</summary><pre className="cx-code">{state.plan}</pre></details>}
      {state.diff && <details className="cx-tool"><summary>Review changes <Glyph name="next" /></summary><Review text={state.diff} cx /></details>}
      {proposal && !state.busy && !state.external && !state.ask && <button className="review-button" onClick={() => setReviewing(!reviewing)}>{reviewing ? 'Close review' : 'Review plan'}</button>}
      {!state.ask && (state.busy || state.sending || state.external) && <div role="status" className="cx-working">{(state.busy || state.sending || state.externalRunning) && <i className="cx-pulse" />}
        {state.busy ? 'Working · ' + duration(Math.max(0, seconds)) : state.sending ? 'Sending…' : state.externalRunning ? 'Following local Codex' : 'Open in Codex · queue only'}
        {state.external && <button onClick={() => codexAction('App')}>Open in Codex</button>}
      </div>}
    </main>
    <div className="cx-bottom agent-bottom">{resume}
      {state.ask && <AskCard key={state.ask.id} ask={state.ask} codexMode />}
      <CodexComposer state={state} proposal={reviewing ? proposal : ''} history={() => setHistory(true)} />
    </div>
    {history && <div className="cx-overlay scroll"><CodexHistory state={state} close={() => setHistory(false)} /></div>}
  </div>
}

function App() {
  const [received, setState] = useState(lastState)
  const state = useMemo(() => quietState(received), [received])
  const [mode, setMode] = useState<Mode>('search')
  const [history, setHistory] = useState(false)
  const [find, setFind] = useState('')
  const [matches, setMatches] = useState({ index: 0, total: 0 })
  const [findStep, setFindStep] = useState(0)
  const [divider, setDivider] = useState(36)
  const [clearInput, setClearInput] = useState(0)
  const input = useRef<HTMLTextAreaElement>(null)
  const panel = useRef<HTMLElement>(null)
  const media = useRef(() => {})
  const flushList = useRef(() => {})
  const flushNote = useRef(() => {})
  const [screen, setScreen] = useState<Screen>('feed')
  // 按老板键进来的才能按 Esc 回去，自己打开 Claude 时按 Esc 不会露出帖子
  const [hiding, setHiding] = useState(false)
  const covered = screen !== 'feed'
  const show = (next: Screen, boss = false) => {
    if (next === screen) return
    setScreen(next)
    setHiding(boss)
    if (next !== 'feed') setHistory(false)
    send({ type: next === 'feed' ? 'uncover' : 'cover', value: next })
  }
  const nav = <ViewNav screen={screen} show={show} disguise={state.disguise} />
  // 真有任务在跑就展示真的，没有才放动画
  const cover = (next: boolean) => show(next ? codex.busy || codex.externalRunning ? 'codex' : lastClaude.busy ? 'claude' : 'cover' : 'feed', next)
  useEffect(() => {
    if (!state.disguise) {
      if (screen === 'cover') show('feed')
      return
    }
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229) return
      // 有菜单、命令列表或历史框时先关掉它们
      // 忽略后台页面和展开的工具输出，避免它们吞掉老板键。
      const current = Array.from(document.querySelectorAll<HTMLElement>('.app:not([inert])')).find(el => el.getClientRects().length)
      if (!current || current.querySelector('dialog[open], .cx-overlay, .brand form')) return
      const menus = current.querySelectorAll<HTMLDetailsElement>('.menu[open]')
      if (current.querySelector('.commands') && document.activeElement?.tagName === 'TEXTAREA') return
      if (covered && (!hiding || menus.length)) return
      if (!covered && menus.length) {
        menus.forEach(menu => { menu.open = false })
        event.preventDefault()
        event.stopPropagation()
        return
      }
      event.preventDefault()
      event.stopPropagation()
      cover(!covered)
    }
    const onCover = () => { if (!covered) cover(true) }
    window.addEventListener('keydown', onKey, true)
    coverListeners.add(onCover)
    return () => {
      window.removeEventListener('keydown', onKey, true)
      coverListeners.delete(onCover)
    }
  }, [state.disguise, screen, hiding])

  useLayoutEffect(() => {
    stateListeners.add(setState)
    setState(lastState)
    return () => { stateListeners.delete(setState) }
  }, [])
  useLayoutEffect(() => {
    document.documentElement.dataset.theme = state.dark ? 'dark' : 'light'
    document.documentElement.dataset.skin = state.disguise ? 'claude' : 'classic'
    document.documentElement.style.setProperty('--scale', String(state.scale))
  }, [state.dark, state.scale, state.disguise])
  useEffect(() => {
    setFind('')
    if (mode === 'find') setMode('search')
  }, [state.session, state.selected, state.reading])

  const act: Send = (type, data = {}) => {
    if (['open', 'back', 'home', 'previous', 'next', 'search', 'saved', 'restore', 'layout', 'refresh'].includes(type)) {
      flushList.current()
      flushNote.current()
    }
    if (type === 'clearView') setClearInput(value => value + 1)
    send({ type, session: state.session, note: state.selected, ...data })
  }
  const split = state.layout !== 'COMPACT'
  const exploreShown = split || !state.reading
  const readerShown = split || state.reading
  const onFind = (value: string) => {
    if (value) act('revealLoaded')
    setFind(value)
  }
  return <><div className={state.disguise ? 'app agent cc reader-app' : 'app'} inert={covered} onKeyDown={event => {
    const key = event.key.toLowerCase()
    const target = event.target as HTMLElement
    if (event.nativeEvent.isComposing || event.metaKey || event.ctrlKey || event.altKey ||
      target.closest('textarea,input,[contenteditable],dialog,details') || window.getSelection()?.toString()) return
    if (key === 'j') act('next')
    else if (key === 'k') act('previous')
    else if (key === 'r') act('refresh')
    else if (key === 's') { setMode('search'); input.current?.focus() }
    else if (key === 'c' && state.note) act('comments')
    else if (key === 'i' && state.note?.images) state.disguise ? media.current() : act('preview', { number: 0 })
    else if (key === 'escape' && state.reading) act('back')
    else return
    event.preventDefault()
  }}>
    {state.disguise ? <ClaudeHeader state={state} act={act} openHistory={() => setHistory(true)} cover={() => cover(true)} nav={nav} />
      : <Header state={state} act={act} openHistory={() => setHistory(true)} nav={nav} />}
    <main className={`main ${state.layout.toLowerCase()}`} ref={panel} style={{ '--split': `${divider}%` } as React.CSSProperties}>
      <Explore state={state} act={act} visible={exploreShown} flush={flushList} />
      {split && <div className="divider" role="separator" tabIndex={0} aria-label="调整分栏比例"
        aria-valuemin={18} aria-valuemax={72} aria-valuenow={divider}
        onKeyDown={event => {
          if (!['ArrowDown', 'ArrowUp', 'ArrowLeft', 'ArrowRight'].includes(event.key)) return
          event.preventDefault()
          const increment = ['ArrowDown', 'ArrowRight'].includes(event.key) ? 3 : -3
          setDivider(value => Math.min(72, Math.max(18, value + increment)))
        }}
        onPointerDown={event => event.currentTarget.setPointerCapture(event.pointerId)}
        onPointerMove={event => {
          if (!event.currentTarget.hasPointerCapture(event.pointerId) || !panel.current) return
          const rectangle = panel.current.getBoundingClientRect()
          const horizontal = state.layout === 'WIDE' && rectangle.width >= 700
          const ratio = horizontal ? (event.clientX - rectangle.left) / rectangle.width : (event.clientY - rectangle.top) / rectangle.height
          setDivider(Math.min(72, Math.max(18, Math.round(ratio * 100))))
        }} />}
      <Reader state={state} act={act} visible={readerShown} find={find} findStep={findStep}
        setMatches={setMatches} toggleMedia={media} flush={flushNote} />
    </main>
    <Composer state={state} act={act} mode={mode} setMode={setMode} inputRef={input} onFind={onFind} find={find}
      matches={matches} step={(delta: number) => setFindStep(value => value + delta)} clearInput={clearInput}
      history={() => setHistory(true)} toggleMedia={() => media.current()} />
    {history && <HistoryDialog state={state} act={act} close={() => setHistory(false)} />}
  </div>
  {screen === 'cover' && <Cover nav={nav} close={() => cover(false)} />}
  {/* 隐藏时暂停订阅和定时器，切回来保留草稿、会话选项和滚动位置。 */}
  <React.Activity mode={screen === 'codex' ? 'visible' : 'hidden'}><CodexScreen nav={nav} /></React.Activity>
  <React.Activity mode={screen === 'claude' ? 'visible' : 'hidden'}><ClaudeScreen nav={nav} leave={() => show('feed')} /></React.Activity></>
}

createRoot(document.getElementById('root')!).render(<App />)

// Vite 开发模式使用本地演示数据，可脱离 GoLand 验证布局和交互。
if (import.meta.env.DEV) {
  const sample: Note = {
    title: '把周末留给山里的风', author: '山间邮差', body: '清晨上山时，松叶上还有昨夜的雨。\n\n沿着碎石小路慢慢往上走，避开最晒的一段，最后在老松树旁坐了一会。🌿',
    liked: '128', images: 2, loaded: 1, total: '2', moreComments: false,
    comments: [{ key: '0', author: '北窗', content: '喜欢这样的周末。雨后上山一路都很安静。', liked: '8', replyCount: 1,
      replies: [{ key: '0/0', author: '山间邮差', replyTo: '北窗', content: '是的，清晨最好。', replies: [] }] }],
  }
  const cards: Card[] = [
    { id: 'walk', title: sample.title, author: sample.author, cover: false, summary: sample.body, liked: '128', comments: '2' },
    { id: 'desk', title: '给每天用的桌面留出一点空间', author: '白昼', cover: false, summary: '把灯放到左手边，终于给整块桌面留出了写字的位置。', liked: '62' },
    { id: 'tea', title: '雨天泡一杯乌龙', author: '青苔', cover: false, summary: null, liked: '24' },
  ]
  const theme = new URLSearchParams(location.search).get('theme')
  let mock: State = { ...emptyState, disguise: new URLSearchParams(location.search).get('skin') !== 'classic', dark: theme ? theme === 'dark' : emptyState.dark,
    session: 1, listRequest: null, listStatus: '', connection: 'CONNECTED', platform: 'xiaohongshu', cards,
    platforms: [{ id: 'xiaohongshu', title: '小红书 / Xiaohongshu', enabled: true, moreComments: true },
      { id: 'zhihu', title: '知乎 / Zhihu', enabled: false, moreComments: false }],
    history: [{ id: 1, kind: 'FEED', query: '', time: Date.now(), count: 3, visited: 0 } as History],
  }
  let chat: ClaudeUpdate = { reset: true, total: 0, changes: [], session: '', title: '', busy: false, since: 0, outcome: '', notice: '', live: '',
    model: 'opus', effort: 'medium', mode: 'acceptEdits', jump: true, ask: null,
    models: [{ value: 'opus', name: 'Opus 5.5', description: 'Best for everyday, complex tasks', efforts: ['low', 'medium', 'high', 'xhigh', 'max'] },
      { value: 'haiku', name: 'Haiku 5.5', description: 'Fastest for quick answers', efforts: ['low', 'medium'] }],
    commands: ['code-review', 'skill-jira', 'compact', 'release-train'].map(name => ({ name, description: `About ${name}` })),
    sessions: [{ id: 's1', title: '老板界面动态化', time: Date.now(), status: 'busy' }, { id: 's2', title: '缩略图与评论', time: Date.now() - 9e6, status: '' }], files: ['src/main.go', 'src/session.go'] }
  const chatItems: ClaudeItem[] = []
  const talk = (update: Partial<ClaudeUpdate>, ...added: Partial<ClaudeItem>[]) => {
    added.forEach(item => chatItems.push({ id: `m${chatItems.length}`, kind: 'text', text: '', name: '', target: '', running: false, error: false, ...item }))
    chat = { ...chat, ...update, reset: true, total: chatItems.length, changes: chatItems.map((item, index) => ({ index, item })) }
    window.codefishClaude(chat)
  }
  const replace = (update: Partial<State>) => { mock = { ...mock, ...update, revision: mock.revision + 1 }; window.codefishState(mock) }
  window.codefishAttach((raw: string) => {
    const action: Action = JSON.parse(raw)
    if (action.type === 'ready') { replace({}); talk({}) }
    if (action.type === 'claudeSend') {
      talk({ busy: true, accepted: action.keys?.[0], since: Date.now(), session: 's3', title: action.value!.slice(0, 40), outcome: '' }, { kind: 'user', text: action.value })
      window.setTimeout(() => talk({}, { text: '先看一下 **入口**，再改 `main.go`。\n\n```go\nfunc main() {}\n```' },
        { kind: 'tool', name: 'Edit', target: 'main.go', text: '- old\n+ new' }), 1500)
      window.setTimeout(() => talk({ ask: { id: 'a1', tool: 'Bash', detail: 'go test ./...', questions: [] } }), 3000)
    }
    if (action.type === 'claudeAnswer') talk({ ask: null, busy: false, outcome: 'done' }, { text: '改好了。' })
    if (action.type === 'claudeSeen') talk({ outcome: '' })
    if (action.type === 'claudeConfig') {
      const [key, value] = action.value!.split('=')
      talk({ [key]: key === 'jump' ? value === 'true' : value })
    }
    if (action.type === 'open' || action.type === 'next' || action.type === 'previous') {
      const card = action.type === 'open' ? mock.cards.find(card => card.id === action.note)
        : mock.cards[mock.position - 1 + (action.type === 'next' ? 1 : -1)]
      if (card) replace({ reading: true, selected: card.id, position: mock.cards.indexOf(card) + 1, visited: 1,
        note: { ...sample, title: card.title, author: card.author } })
    }
    if (action.type === 'back') replace({ reading: false })
    if (action.type === 'home' || action.type === 'restore') replace({ reading: false, kind: 'FEED', cards, filter: '', query: '' })
    if (action.type === 'layout' && action.value) replace({ layout: action.value })
    if (action.type === 'depth' && (action.value === 'QUICK' || action.value === 'STANDARD' || action.value === 'DEEP')) {
      replace({ depth: action.value, showComments: action.value !== 'QUICK' })
    }
    if (action.type === 'comments') replace({ showComments: !mock.showComments })
    if (action.type === 'revealLoaded') replace({ showComments: true })
    if (action.type === 'save') replace({ saved: !mock.saved })
    if (action.type === 'saved') replace({ kind: 'SAVED', cards: mock.saved ? [cards[0]] : [], reading: false })
    if (action.type === 'filter' || action.type === 'search') {
      const value = action.value || ''
      replace({ reading: false, filter: action.type === 'filter' ? value : '', query: action.type === 'search' ? value : mock.query,
        cards: cards.filter(card => [card.title, card.author, card.summary].some(text => text?.includes(value))),
        kind: action.type === 'search' ? 'SEARCH' : mock.kind })
    }
    if (action.type === 'clearView') replace({ note: null, selected: null, reading: false, position: 0 })
    if (action.type === 'anchor' && action.anchor) {
      mock = { ...mock, [action.note ? 'noteAnchor' : 'listAnchor']: action.anchor }
    }
  }, 'development')
  window.codefishWork({ file: 'main.go', line: 199, sources: [{ file: 'main.go', start: 198, lines: ['// Record 记下最近一条回答',
    'func (s *printSink) Record(ctx context.Context, event agent.Event) error {', '\tif event.Type == agent.EventAssistantMessage {',
    '\t\ts.last = event.Assistant', '\t}', '\treturn nil', '}', '', '// readPrintPrompt 拼出 print 模式的问题',
    'func readPrintPrompt(args []string) (string, error) {', '\tif len(args) == 0 {', '\t\treturn "", errEmptyPrompt', '\t}',
    '\treturn strings.Join(args, " "), nil', '}', '', 'func run(ctx context.Context, sink *printSink) error {', '\tprompt, err := readPrintPrompt(os.Args[1:])',
    '\tif err != nil {', '\t\treturn err', '\t}', '\treturn sink.Record(ctx, agent.NewEvent(prompt))', '}'] }] })
}
