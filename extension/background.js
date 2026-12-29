// A full tab, not a small pop-up: a pop-up closes on the first click elsewhere and stops the work.
chrome.action.onClicked.addListener(() => chrome.tabs.create({ url: chrome.runtime.getURL('app.html') }));
