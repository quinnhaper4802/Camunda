"use strict";
// A file of its own: the app's content security policy doesn't run scripts inside a page
document.getElementById("print").addEventListener("click", () => window.print());
