// Spatial Frosted-Glass Toast Notification Stack

import { ICONS } from './icons.js';

export class ToastManager {
  constructor(container) {
    this.container = container;
  }

  /**
   * Show a non-blocking spatial toast notification.
   * @param {string} message Primary Chinese message
   * @param {object} [options]
   * @param {'info'|'success'|'warn'|'error'} [options.type='info']
   * @param {string} [options.subtext]
   * @param {number} [options.duration=3400]
   * @param {{ label: string, onClick: () => void }} [options.action]
   */
  show(message, options = {}) {
    if (!this.container) return null;
    const {
      type = 'info',
      subtext = '',
      duration = 3400,
      action = null,
    } = options;

    // Limit visible toast stack to 3 items so viewport stays clean in VR
    while (this.container.children.length >= 3) {
      this.container.firstElementChild?.remove();
    }

    const el = document.createElement('div');
    el.className = `toast-item is-${type}`;
    el.setAttribute('role', 'status');

    const iconMap = {
      success: ICONS.checkCircle,
      warn: ICONS.shieldAlert,
      error: ICONS.shieldAlert,
      info: ICONS.info,
    };

    const iconEl = document.createElement('span');
    iconEl.className = 'toast-icon';
    iconEl.innerHTML = iconMap[type] || ICONS.info;

    const bodyEl = document.createElement('div');
    bodyEl.className = 'toast-body';

    const textEl = document.createElement('div');
    textEl.className = 'toast-text';
    textEl.textContent = message;
    bodyEl.appendChild(textEl);

    if (subtext) {
      const subEl = document.createElement('div');
      subEl.className = 'toast-sub';
      subEl.textContent = subtext;
      bodyEl.appendChild(subEl);
    }

    el.appendChild(iconEl);
    el.appendChild(bodyEl);

    let timer = null;
    const dismiss = () => {
      if (timer) clearTimeout(timer);
      if (el.classList.contains('is-leaving')) return;
      el.classList.add('is-leaving');
      setTimeout(() => el.remove(), 190);
    };

    if (action && action.label) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'toast-action';
      btn.textContent = action.label;
      btn.addEventListener('click', (e) => {
        e.stopPropagation();
        try {
          action.onClick?.();
        } finally {
          dismiss();
        }
      });
      el.appendChild(btn);
    }

    this.container.appendChild(el);
    if (duration > 0) {
      timer = setTimeout(dismiss, duration);
    }

    return { dismiss };
  }

  info(msg, opts) { return this.show(msg, { ...opts, type: 'info' }); }
  success(msg, opts) { return this.show(msg, { ...opts, type: 'success' }); }
  warn(msg, opts) { return this.show(msg, { ...opts, type: 'warn' }); }
  error(msg, opts) { return this.show(msg, { ...opts, type: 'error', duration: 4800 }); }
}
