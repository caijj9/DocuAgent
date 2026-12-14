'use strict';

const $ = id => document.getElementById(id);
const views = [...document.querySelectorAll('.view')];
const navigation = [...document.querySelectorAll('.nav')];
const state = {
  courseId: null,
  sessionId: null,
  mode: 'qa',
  view: 'chat',
  documentCount: 0,
  locks: new Set(),
  abort: null
};
const welcome = $('welcome');
let toastTimer;
let documentRequest = 0;
let wrongRequest = 0;
let sessionRequest = 0;

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function icon(name) {
  const namespace = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(namespace, 'svg');
  const use = document.createElementNS(namespace, 'use');
  svg.setAttribute('class', 'icon');
  svg.setAttribute('aria-hidden', 'true');
  use.setAttribute('href', '/icons.svg#' + name);
  svg.append(use);
  return svg;
}

function toast(text) {
  $('toast').textContent = text;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').hidden = true; }, 5500);
}

function emptyState(symbol, text, actionLabel, action) {
  const container = element('div', 'empty-state');
  const mark = element('span', 'empty-icon');
  mark.append(icon(symbol));
  container.append(mark, element('p', '', text));
  if (action) {
    const button = element('button', 'secondary', actionLabel);
    button.type = 'button';
    button.onclick = action;
    container.append(button);
  }
  return container;
}

function showLoading(container) {
  const placeholder = element('div', 'skeleton');
  placeholder.setAttribute('role', 'status');
  placeholder.append(element('span', 'sr-only', '正在加载…'));
  container.replaceChildren(placeholder);
}

const systemTheme = matchMedia('(prefers-color-scheme: dark)');
const themeKey = 'docuagent_theme';
let themePreference;
try {
  const saved = localStorage.getItem(themeKey);
  if (saved === 'light' || saved === 'dark') themePreference = saved;
} catch {
  // The toggle can still work for the current page.
}

function applyTheme() {
  const theme = themePreference || (systemTheme.matches ? 'dark' : 'light');
  document.documentElement.dataset.theme = theme;
  const label = theme === 'dark' ? '切换为浅色' : '切换为深色';
  $('themeToggle').setAttribute('aria-label', label);
  $('themeToggle').title = label;
}

$('themeToggle').onclick = () => {
  themePreference = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
  try {
    localStorage.setItem(themeKey, themePreference);
  } catch {
    // The current page still uses the selected theme.
  }
  applyTheme();
};
systemTheme.addEventListener('change', applyTheme);
applyTheme();

async function api(url, body, options = {}) {
  const multipart = body instanceof FormData;
  const response = await fetch(url, {
    method: body ? 'POST' : 'GET',
    headers: body && !multipart ? { 'Content-Type': 'application/json' } : {},
    body: multipart ? body : body ? JSON.stringify(body) : undefined,
    ...options
  });
  let result;
  try {
    result = await response.json();
  } catch {
    throw Error('服务暂时不可用，请检查是否已经启动');
  }
  if (!response.ok || result.code !== 0) {
    const error = new Error(result.msg || '操作没有完成，请重试');
    error.code = result.code;
    throw error;
  }
  return result.data;
}

function lock(name, active) {
  if (active) state.locks.add(name);
  else state.locks.delete(name);

  const busy = state.locks.size > 0;
  const blocked = busy || !state.courseId;
  const sessionSelect = $('sessionSelect');
  sessionSelect.disabled = blocked || sessionSelect.options.length < 2;
  $('retrySessions').disabled = blocked;
  $('courseSelect').disabled = busy || !state.courseId;
  $('createCourse').disabled = busy;
  for (const id of ['sendButton', 'newSession', 'generateButton', 'uploadButton']) {
    $(id).disabled = blocked;
  }
  const chatting = state.locks.has('chat');
  $('cancelAnswer').hidden = !chatting;
  $('cancelAnswer').disabled = false;
  $('qaMode').disabled = chatting;
  $('agentMode').disabled = chatting;
  $('questionInput').readOnly = chatting;
}

function chooseView(view) {
  if (view !== state.view) window.scrollTo(0, 0);
  state.view = view;
  for (const section of views) section.classList.toggle('active', section.id === view + 'View');
  for (const button of navigation) {
    const active = button.dataset.view === view;
    button.classList.toggle('active', active);
    if (active) button.setAttribute('aria-current', 'page');
    else button.removeAttribute('aria-current');
  }
  if (view === 'materials') loadDocuments();
  if (view === 'wrong') loadWrong();
}

for (const button of document.querySelectorAll('[data-view]')) {
  button.addEventListener('click', () => chooseView(button.dataset.view));
}

function openCourseDialog() {
  if (!state.locks.size && !$('courseDialog').open) {
    $('courseError').textContent = '';
    $('courseDialog').showModal();
  }
}

function requireCourse() {
  if (state.courseId) return true;
  openCourseDialog();
  return false;
}

function updateWelcome() {
  const hasCourse = Boolean(state.courseId);
  const hasDocuments = state.documentCount > 0;
  const courseName = $('courseSelect').selectedOptions[0]?.textContent || '';
  $('documentCount').textContent = String(state.documentCount);
  $('welcomeTitle').textContent = hasCourse ? '开始一段学习对话' : '先创建一门课程';
  $('welcomeDescription').textContent = !hasCourse
    ? '创建课程后，就可以上传课件、提问和练习。'
    : hasDocuments
      ? '问一个知识点，或继续追问课件中的细节。'
      : '添加课件后，就可以针对这门课程提问。';
  document.querySelector('.suggestions').hidden = !hasDocuments || !courseName.includes('编译');
  const button = $('welcomeUpload');
  button.textContent = hasCourse ? (hasDocuments ? '查看课程资料' : '添加课件') : '创建课程';
  button.className = hasDocuments ? 'subtle' : 'secondary';
  button.onclick = openMaterials;
}

function clearMessages() {
  $('messages').replaceChildren(welcome);
  welcome.hidden = false;
  $('questionInput').value = '';
}

async function loadSessions() {
  const request = ++sessionRequest;
  const courseId = state.courseId;
  const select = $('sessionSelect');
  const retry = $('retrySessions');
  const status = $('sessionStatus');
  retry.hidden = true;
  select.replaceChildren(new Option(courseId ? '正在加载…' : '请先选择课程', ''));
  select.disabled = true;
  status.textContent = '';
  if (!courseId) return;
  try {
    const sessions = await api('/session?' + new URLSearchParams({ courseId }));
    if (request !== sessionRequest) return;
    const placeholder = new Option(sessions.length ? '选择一段历史对话' : '本课程暂无历史对话', '');
    placeholder.disabled = true;
    select.replaceChildren(placeholder);
    for (const session of sessions) {
      const time = new Date(session.createdAt).toLocaleString('zh-CN', { hour12: false });
      select.append(new Option(time, session.sessionId));
    }
    select.value = sessions.some(session => session.sessionId === state.sessionId) ? state.sessionId : '';
    select.disabled = state.locks.size > 0 || !sessions.length;
  } catch {
    if (request !== sessionRequest) return;
    select.replaceChildren(new Option('历史对话加载失败', ''));
    status.textContent = '历史对话加载失败';
    retry.hidden = false;
    retry.disabled = state.locks.size > 0;
  }
}

$('retrySessions').onclick = loadSessions;
$('sessionSelect').onchange = async event => {
  const select = event.currentTarget;
  const id = select.value;
  if (!id || id === state.sessionId || state.locks.size || !state.courseId) return;
  lock('history', true);
  try {
    const params = new URLSearchParams({ courseId: state.courseId });
    const turns = await api('/session/' + encodeURIComponent(id) + '/history?' + params);
    state.sessionId = id;
    clearMessages();
    for (const turn of turns) {
      message('user', turn.user);
      message('assistant', turn.assistant);
    }
    $('sessionStatus').textContent = turns.length ? '已加载 ' + turns.length + ' 轮历史对话' : '这段对话暂无消息';
  } catch (error) {
    toast(error.message);
    await loadSessions();
  } finally {
    lock('history', false);
  }
};

function resetPractice() {
  $('generateStatus').textContent = '';
  $('generateStatus').classList.remove('error-text');
  $('questionList').replaceChildren(
    state.courseId
      ? emptyState('practice', '选一个知识点，生成本课程的练习题。', '填写知识点', () => $('topicInput').focus())
      : emptyState('practice', '创建课程并添加课件后即可生成练习。', '创建课程', openCourseDialog)
  );
}

async function changeCourse() {
  state.courseId = Number($('courseSelect').value) || null;
  state.sessionId = null;
  state.documentCount = 0;
  clearMessages();
  updateWelcome();
  resetPractice();
  $('wrongList').replaceChildren();
  $('wrongSummary').textContent = '当前课程';
  $('uploadForm').reset();
  $('chosenFile').textContent = '尚未选择文件';
  $('uploadStatus').textContent = '';
  if (state.view === 'wrong') loadWrong();
  await Promise.all([loadDocuments(), loadSessions()]);
}

async function loadCourses(selected) {
  const courses = await api('/course');
  $('courseSelect').replaceChildren();
  if (!courses.length) {
    $('courseSelect').append(new Option('先创建一门课程', ''));
  } else {
    for (const course of courses) $('courseSelect').append(new Option(course.name, course.id));
    const preferredCourse = courses.find(course => String(course.id) === String(selected));
    $('courseSelect').value = String((preferredCourse ?? courses[0]).id);
  }
  await changeCourse();
}

async function recoverMissingCourse() {
  state.documentCount = 0;
  updateWelcome();
  if (state.locks.has('course-refresh')) return false;
  lock('course-refresh', true);
  try {
    await loadCourses(state.courseId);
    return true;
  } catch (error) {
    toast(error.message);
    return false;
  } finally {
    lock('course-refresh', false);
  }
}

async function initialize() {
  if (state.locks.has('init')) return;
  lock('init', true);
  try {
    await loadCourses();
  } catch (error) {
    $('courseSelect').replaceChildren(new Option('课程加载失败', ''));
    $('welcomeTitle').textContent = '暂时无法加载课程';
    $('welcomeDescription').textContent = error.message;
    $('welcomeUpload').textContent = '重新加载';
    $('welcomeUpload').onclick = initialize;
    resetPractice();
    toast(error.message);
  } finally {
    lock('init', false);
  }
}

$('courseSelect').onchange = changeCourse;
$('createCourse').onclick = openCourseDialog;
$('closeCourseDialog').onclick = () => $('courseDialog').close();
$('courseForm').onsubmit = async event => {
  event.preventDefault();
  const name = $('newCourseName').value.trim();
  if (!name || state.locks.size) return;
  const button = event.submitter;
  button.disabled = true;
  lock('course', true);
  $('courseError').textContent = '';
  try {
    const params = new URLSearchParams({
      name,
      description: $('newCourseDescription').value.trim()
    });
    const courseId = await api('/course?' + params, undefined, { method: 'POST' });
    $('courseDialog').close();
    $('courseForm').reset();
    await loadCourses(courseId);
    toast('课程已创建，接下来添加课件');
    chooseView('materials');
  } catch (error) {
    if ($('courseDialog').open) $('courseError').textContent = error.message;
    else toast(error.message);
  } finally {
    button.disabled = false;
    lock('course', false);
  }
};

$('newSession').onclick = () => {
  state.sessionId = null;
  clearMessages();
  loadSessions();
  $('questionInput').focus();
  toast('已开始新对话');
};

function setMode(value) {
  if (state.locks.has('chat')) return;
  state.mode = value;
  const qa = value === 'qa';
  for (const [id, selected] of [['qaMode', qa], ['agentMode', !qa]]) {
    $(id).classList.toggle('selected', selected);
    $(id).setAttribute('aria-pressed', String(selected));
  }
  $('composerHint').textContent = qa ? 'Enter 发送，Shift + Enter 换行' : '查询答题记录或收藏指定题目';
  $('questionInput').placeholder = qa
    ? '问问当前课程的知识点…'
    : '例如：我最近哪些题答错过？';
}

$('qaMode').onclick = () => setMode('qa');
$('agentMode').onclick = () => setMode('agent');
function openMaterials() {
  if (requireCourse()) chooseView('materials');
}
$('welcomeUpload').onclick = openMaterials;
for (const button of document.querySelectorAll('[data-question]')) {
  button.onclick = () => {
    $('questionInput').value = button.dataset.question;
    $('questionInput').focus();
  };
}

function scrollMessages() {
  const list = $('messages');
  list.scrollTop = list.scrollHeight;
}

function message(role, text) {
  welcome.hidden = true;
  const article = element('article', 'message ' + role);
  const avatar = element('div', 'avatar');
  avatar.setAttribute('aria-hidden', 'true');
  avatar.append(role === 'user' ? document.createTextNode('我') : icon('book'));
  const content = element('div', 'message-content');
  const body = element('div', 'answer-text', text);
  const status = element('div', 'message-status');
  content.append(element('div', 'message-label', role === 'user' ? '你' : 'DocuAgent'), body, status);
  article.append(avatar, content);
  $('messages').append(article);
  scrollMessages();
  return { content, body, status, refs: null };
}

function showReferences(view, references) {
  view.refs?.remove();
  const list = element('div', 'reference-list');
  for (const ref of references) {
    const details = element('details', 'reference');
    details.dataset.index = ref.index;
    details.append(
      element('summary', '', '[' + ref.index + '] ' + ref.documentName),
      element('pre', '', ref.snippet)
    );
    list.append(details);
  }
  view.refs = list;
  view.content.append(list);
}

function finalText(view, text, references) {
  view.body.replaceChildren();
  let last = 0;
  for (const match of text.matchAll(/\[(\d+)\]/g)) {
    view.body.append(document.createTextNode(text.slice(last, match.index)));
    const ref = references.find(row => row.index === Number(match[1]));
    if (ref) {
      const button = element('button', 'citation', match[0]);
      button.type = 'button';
      button.setAttribute('aria-label', '展开引用 ' + match[1]);
      button.onclick = () => {
        const details = view.refs?.querySelector('[data-index="' + ref.index + '"]');
        if (details) {
          details.open = true;
          details.scrollIntoView({ block: 'nearest' });
        }
      };
      view.body.append(button);
    } else {
      view.body.append(document.createTextNode(match[0]));
    }
    last = match.index + match[0].length;
  }
  view.body.append(document.createTextNode(text.slice(last)));
}

function showTools(view, traces) {
  if (!traces?.length) return;
  const details = element('details', 'tool-details');
  details.append(element('summary', '', '已执行 ' + traces.length + ' 次学习工具操作'));
  for (const trace of traces) {
    let result = trace.result;
    try {
      result = JSON.stringify(JSON.parse(result), null, 2);
    } catch {
      // Keep the returned text when it is not JSON.
    }
    details.append(element('p', '', trace.tool + ' · ' + trace.parameters), element('pre', '', result));
  }
  view.content.append(details);
}

async function streamAnswer(body, view, signal) {
  const response = await fetch('/qa/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal
  });
  if (!response.headers.get('content-type')?.includes('text/event-stream')) {
    const result = await response.json();
    throw Error(result.msg || '回答请求未完成');
  }
  if (!response.body) throw Error('浏览器不支持流式读取');

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let done = false;
  let references = [];

  function packet(raw) {
    let event = 'message';
    const data = [];
    for (const line of raw.split('\n')) {
      if (line.startsWith('event:')) event = line.slice(6).trim();
      if (line.startsWith('data:')) data.push(line.slice(5).trimStart());
    }
    if (!data.length) return;
    const value = JSON.parse(data.join('\n'));
    if (event === 'status') view.status.textContent = value.text + '…';
    if (event === 'references') {
      references = value;
      showReferences(view, references);
    }
    if (event === 'delta') {
      view.body.append(document.createTextNode(value.text));
      view.status.textContent = '正在显示回答…';
      scrollMessages();
    }
    if (event === 'error') throw Error(value.msg || '回答没有完成');
    if (event === 'done') {
      done = true;
      references = value.references || references;
      showReferences(view, references);
      finalText(view, value.answer, references);
    }
  }

  try {
    while (true) {
      const part = await reader.read();
      buffer = (buffer + decoder.decode(part.value, { stream: !part.done })).replace(/\r\n/g, '\n');
      let boundary;
      while ((boundary = buffer.indexOf('\n\n')) >= 0) {
        packet(buffer.slice(0, boundary));
        buffer = buffer.slice(boundary + 2);
      }
      if (part.done) break;
    }
    if (buffer.trim()) packet(buffer);
    if (!done) throw Error('连接已结束，回答未完整返回，请重试');
  } finally {
    reader.releaseLock();
  }
}

$('chatForm').onsubmit = async event => {
  event.preventDefault();
  const question = $('questionInput').value.trim();
  if (!question || state.locks.size || !requireCourse()) return;

  message('user', question);
  $('questionInput').value = '';
  const view = message('assistant', '');
  view.status.textContent = '正在准备回答…';
  lock('chat', true);
  const started = performance.now();
  const controller = new AbortController();
  state.abort = controller;

  try {
    if (!state.sessionId) {
      const session = await api('/session', { courseId: state.courseId });
      state.sessionId = session.sessionId;
      loadSessions();
    }
    const body = { question, courseId: state.courseId, sessionId: state.sessionId };
    if (state.mode === 'qa') {
      await streamAnswer(body, view, controller.signal);
    } else {
      const result = await api('/agent/chat', body, { signal: controller.signal });
      const references = result.references || [];
      showReferences(view, references);
      finalText(view, result.answer, references);
      showTools(view, result.toolCalls);
    }
    view.status.textContent = '已完成 · ' + ((performance.now() - started) / 1000).toFixed(1) + ' 秒';
  } catch (error) {
    const stopped = error.name === 'AbortError';
    view.status.textContent = stopped ? '已停止显示' : '未完成：' + error.message;
    view.status.classList.add('error-text');
    if (!view.body.textContent) {
      view.body.textContent = stopped ? '可以重新提问，或开始新对话。' : '本次未获得完整回答，请稍后重试。';
    }
  } finally {
    state.abort = null;
    lock('chat', false);
    scrollMessages();
    if (state.view === 'chat') $('questionInput').focus();
  }
};

$('cancelAnswer').onclick = () => {
  $('cancelAnswer').disabled = true;
  state.abort?.abort();
};
$('questionInput').onkeydown = event => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    $('chatForm').requestSubmit();
  }
};

async function loadDocuments() {
  const courseId = state.courseId;
  const request = ++documentRequest;
  const list = $('documentList');
  if (!courseId) {
    list.replaceChildren(emptyState('folder', '创建课程后即可添加课件。', '创建课程', openCourseDialog));
    return;
  }

  showLoading(list);
  try {
    const documents = await api('/document?courseId=' + courseId);
    if (request !== documentRequest || courseId !== state.courseId) return;
    state.documentCount = documents.filter(doc => doc.status === 'DONE').length;
    updateWelcome();
    if (!documents.length) {
      list.replaceChildren(emptyState('folder', '这门课还没有课件。', '选择文件', () => $('uploadFile').click()));
      return;
    }
    const statuses = { DONE: '可用于学习', PARSING: '正在解析', INDEXING: '正在建立索引', FAILED: '处理失败' };
    list.replaceChildren(...documents.map(doc => {
      const row = element('article', 'document-row');
      const mark = element('span', 'file-icon');
      mark.append(icon('file'));
      const info = element('div', 'file-info');
      const count = doc.charCount == null ? '字数待确认' : doc.charCount.toLocaleString() + ' 字符';
      info.append(element('b', '', doc.originalName), element('small', '', count));
      const style = doc.status === 'FAILED' ? ' failed' : doc.status === 'DONE' ? ' ready' : '';
      row.append(mark, info, element('span', 'document-status' + style, statuses[doc.status] || doc.status));
      return row;
    }));
  } catch (error) {
    if (request !== documentRequest || courseId !== state.courseId) return;
    if (error.code === 1001 && await recoverMissingCourse()) return;
    list.replaceChildren(emptyState('folder', error.message, '重新加载', loadDocuments));
  }
}

$('refreshDocuments').onclick = loadDocuments;
$('uploadFile').onchange = () => {
  $('chosenFile').textContent = $('uploadFile').files[0]?.name || '尚未选择文件';
};
$('uploadForm').onsubmit = async event => {
  event.preventDefault();
  if (!requireCourse() || state.locks.size) return;
  const file = $('uploadFile').files[0];
  if (!file) return;
  if (file.size > 50 * 1024 * 1024) {
    toast('文件超过 50 MB，请先拆分课件');
    return;
  }
  lock('upload', true);
  const status = $('uploadStatus');
  status.classList.remove('error-text');
  status.textContent = '正在处理课件…';

  try {
    const data = new FormData();
    data.append('courseId', state.courseId);
    data.append('file', file);
    const result = await api('/document/upload', data);
    if (result.status !== 'DONE') throw Error('资料处理失败，请检查文件是否包含可提取的文字');
    status.textContent = '课件已可用于提问和练习。';
    $('uploadForm').reset();
    $('chosenFile').textContent = '尚未选择文件';
    await loadDocuments();
    toast('课件处理完成');
  } catch (error) {
    status.textContent = error.message;
    status.classList.add('error-text');
    await loadDocuments();
  } finally {
    lock('upload', false);
  }
};

function renderQuestion(question, index) {
  const card = element('article', 'question-card');
  const meta = element('div', 'question-meta');
  const title = (index ? '练习 ' + index + ' · ' : '') + '判断式单选 · 题号 #' + question.id;
  meta.append(element('span', '', title), element('span', '', '满分 ' + question.maxScore + ' 分'));
  card.append(meta, element('h3', '', question.stem));

  const form = element('form');
  const options = element('div', 'options');
  for (const [i, option] of question.options.entries()) {
    const label = element('label', 'option');
    const radio = element('input');
    radio.type = 'radio';
    radio.name = 'answer-' + question.id;
    radio.value = String.fromCharCode(65 + i);
    radio.required = true;
    label.append(radio, element('span', '', option));
    options.append(label);
  }
  form.append(options);

  const submit = element('button', 'primary', '提交并查看批改');
  const grade = element('div');
  grade.setAttribute('aria-live', 'polite');
  submit.type = 'submit';
  form.append(submit);
  card.append(form, grade);

  let payload;
  form.onsubmit = async event => {
    event.preventDefault();
    if (submit.disabled) return;
    const userAnswer = form.querySelector('input:checked')?.value;
    if (!userAnswer) return;
    submit.disabled = true;
    submit.textContent = '正在批改…';

    // Retry the same answer with its original request ID.
    if (payload?.userAnswer !== userAnswer) {
      payload = { questionId: question.id, userAnswer, durationMs: 0, requestId: crypto.randomUUID() };
    }
    try {
      const result = await api('/answer/submit', payload);
      grade.className = 'grade';
      const score = element('div');
      score.append(element('strong', '', Number(result.score).toFixed(2)), '/ ' + result.maxScore + ' 分');
      grade.replaceChildren(score, element('p', '', result.comment));
      if (result.hitPoints.length) grade.append(element('p', '', '已掌握：' + result.hitPoints.join('；')));
      if (result.missedPoints.length) grade.append(element('p', 'missed', '待巩固：' + result.missedPoints.join('；')));
      grade.append(element('p', '', result.isCorrect ? '这次回答正确。' : '已自动记入错题本。'));
      submit.textContent = '再次提交';
      if (state.view === 'wrong') loadWrong();
    } catch (error) {
      toast(error.message);
      submit.textContent = '重试提交';
    } finally {
      submit.disabled = false;
    }
  };
  return card;
}

$('generateForm').onsubmit = async event => {
  event.preventDefault();
  if (state.locks.size || !requireCourse()) return;
  lock('generate', true);
  const status = $('generateStatus');
  status.classList.remove('error-text');
  status.textContent = '正在根据课件生成练习…';
  try {
    const questions = await api('/question/generate', {
      courseId: state.courseId,
      count: Number($('questionCount').value),
      keyword: $('topicInput').value.trim() || null
    });
    $('questionList').replaceChildren(...questions.map((question, i) => renderQuestion(question, i + 1)));
    status.textContent = '已生成 ' + questions.length + ' 道题。';
  } catch (error) {
    status.textContent = error.code === 1101 ? '本次出题失败，请重试。' : error.message;
    status.classList.add('error-text');
  } finally {
    lock('generate', false);
  }
};

function renderWrong(row) {
  const card = element('article', 'question-card');
  const meta = element('div', 'question-meta');
  meta.append(
    element('span', '', row.source === 'manual' ? '手动收藏' : '自动记录'),
    element('span', '', row.wrongCount ? '累计答错 ' + row.wrongCount + ' 次' : '尚未答错')
  );
  const answer = element('p', 'answer-preview', '最近作答：' + (row.myAnswer || '尚未作答'));
  const correct = element('p', 'answer-preview', '参考答案：' + row.correctAnswer);
  const retry = element('button', 'secondary', '再练一次');
  retry.onclick = async () => {
    const courseId = state.courseId;
    retry.disabled = true;
    try {
      const question = await api('/question/' + row.questionId);
      if (courseId !== state.courseId) return;
      if (question.courseId !== courseId) throw Error('这道题不属于当前课程');
      chooseView('practice');
      $('questionList').replaceChildren(renderQuestion(question));
      $('generateStatus').classList.remove('error-text');
      $('generateStatus').textContent = '正在重练这道题。';
    } catch (error) {
      toast(error.message);
    } finally {
      retry.disabled = false;
    }
  };
  card.append(meta, element('h3', '', row.stem), answer, correct, retry);
  api('/question/' + row.questionId).then(question => {
    const selected = question.options.find(option => option.startsWith(row.correctAnswer + '. '));
    if (selected) correct.textContent = '参考答案：' + selected;
  }).catch(() => {});
  return card;
}

async function loadWrong() {
  const courseId = state.courseId;
  const request = ++wrongRequest;
  const list = $('wrongList');
  if (!courseId) {
    $('wrongSummary').textContent = '当前课程';
    list.replaceChildren(emptyState('bookmark', '创建课程后可在这里查看错题。', '创建课程', openCourseDialog));
    return;
  }

  showLoading(list);
  try {
    const params = new URLSearchParams({ courseId, page: 1, size: 50 });
    const rows = await api('/wrong-question?' + params);
    if (request !== wrongRequest || courseId !== state.courseId) return;
    $('wrongSummary').textContent = rows.length ? '最近 ' + rows.length + ' 道错题或收藏' : '当前课程暂无错题';
    list.replaceChildren(...(rows.length
      ? rows.map(renderWrong)
      : [emptyState('bookmark', '练习中答错的题目会自动出现在这里。', '去练习', () => chooseView('practice'))]));
  } catch (error) {
    if (request !== wrongRequest || courseId !== state.courseId) return;
    if (error.code === 1001 && await recoverMissingCourse()) return;
    list.replaceChildren(emptyState('bookmark', error.message, '重新加载', loadWrong));
  }
}

$('refreshWrong').onclick = loadWrong;
initialize();
