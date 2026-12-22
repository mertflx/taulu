// Render dosyalarının sırası: tavan, lambader, masa.
function salonLights(devices) {
  const ceiling = devices.find(d => d.id === 'salon') || devices.find(d => d.id === 'salon-isik');
  const floor = devices.find(d => d.id === 'lambader');
  const desk = devices.find(d => d.id === 'masa');
  const lights = [ceiling, floor, desk];
  const key = lights.map(d => d && d.on ? '1' : '0').join('');
  if (key !== '011') return key;
  if (floor.brightness != null && desk.brightness != null && floor.brightness <= 10 && desk.brightness <= 10) return 'sinema';
  return key;
}

// Yalnızca geçiş sırasında iki kare tut. Sonraki kare yüklenene kadar eskisi görünür.
function renderer(el) {
  let requested, current, pending;
  return function paint(key) {
    if (key === requested) return;
    requested = key;
    if (pending) pending.onload = pending.onerror = null;
    pending = null;
    if (current && current.dataset.scene === key) return;
    const next = new Image();
    pending = next;
    next.alt = '';
    next.dataset.scene = key;
    next.onload = function () {
      pending = null;
      const old = current;
      current = next;
      el.insertBefore(next, old || null);
      if (!old) return;
      if (old.nextSibling) old.nextSibling.remove();
      old.classList.add('fading');
      setTimeout(function () { old.remove(); }, 620);
    };
    next.onerror = function () {
      pending = requested = null;
      console.warn('Salon görseli yüklenemedi', key);
    };
    next.src = 'salon/' + key + '.webp';
  };
}

export function createSalon(slot) {
  const room = document.createElement('div');
  room.className = 'salon';
  room.setAttribute('role', 'img');
  room.setAttribute('aria-label', 'Salon aydınlatması');
  const paint = renderer(room);
  let home = true, previous, timer;
  function select(key) {
    if (!home && previous !== undefined && previous !== key) {
      room.classList.add('visible');
      clearTimeout(timer);
      timer = setTimeout(function () { room.classList.remove('visible'); }, 3400);
    }
    paint(key);
    previous = key;
  }
  return {
    show() {
      home = true;
      clearTimeout(timer);
      room.className = 'salon';
      slot.appendChild(room);
    },
    hide() {
      home = false;
      room.className = 'salon popup';
      document.getElementById('screen').appendChild(room);
    },
    update(devices) { select(salonLights(devices)); }
  };
}
