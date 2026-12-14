"use strict";

const dayFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeZone: "UTC" });
const timeFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });

/** Builds elements with textContent, so nothing from the answer is ever read as HTML. */
function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props)) {
    if (key === "class") node.className = value;
    else if (value !== undefined && value !== null) node.setAttribute(key, value);
  }
  node.append(...children.filter((child) => child !== null && child !== undefined));
  return node;
}

/** Each kind of day says what it means in words as well as colour, for screen readers and colour blindness. */
function dayKind(uptime) {
  if (uptime === null) return ["none", "no checks"];
  if (uptime >= 99.9) return ["good", "working"];
  if (uptime >= 95) return ["some", "down for part of the day"];
  return ["bad", "down for much of the day"];
}

function render(status) {
  const overall = document.getElementById("status-overall");
  const anyKnown = status.parts.some((part) => part.up !== null);
  overall.className = `status-overall ${!anyKnown ? "" : status.allUp ? "status-good" : "status-bad"}`;
  overall.textContent = !anyKnown ? "The first checks haven't run yet. Try again in a minute."
    : status.allUp ? "✓ Everything is working." : "! Some parts are not working right now. We're on it.";
  document.getElementById("status-checked").textContent = status.checkedAt
    ? `Last checked ${timeFormat.format(new Date(status.checkedAt))}.` : "";
  document.getElementById("status-parts").replaceChildren(...status.parts.map((part) => {
    const now = part.up === null ? el("span", { class: "badge badge-off" }, "Not checked yet")
      : part.up ? el("span", { class: "badge badge-money" }, "✓ Working") : el("span", { class: "badge badge-danger" }, "! Not working");
    const bars = part.days.map((uptime, index) => {
      const [kind, words] = dayKind(uptime);
      const label = `${dayFormat.format(new Date(`${status.days[index]}T12:00:00Z`))}: ${uptime === null ? words : `${uptime}% (${words})`}`;
      return el("span", { class: `status-day status-day-${kind}`, title: label, role: "img", "aria-label": label });
    });
    return el("li", { class: "status-part" },
      el("div", { class: "status-part-head" },
        el("strong", {}, part.name), now,
        el("span", { class: "muted status-uptime" }, part.uptime === null ? "" : `${part.uptime}% over 30 days`)),
      el("div", { class: "status-days" }, ...bars));
  }));
}

async function load() {
  try {
    // No cookies: the page works for anyone, even while signing in is down.
    const response = await fetch("/status.json", { credentials: "omit", headers: { Accept: "application/json" } });
    if (!response.ok) throw new Error(String(response.status));
    render(await response.json());
  } catch {
    const overall = document.getElementById("status-overall");
    overall.className = "status-overall status-bad";
    overall.textContent = "! The bank can't be reached right now. If this page itself loaded, the website is up but the status couldn't be read.";
  }
}

load();
setInterval(load, 60_000);
