// Sends each address of the old GitHub Pages docs to the same topic on the docs site.
(function () {
  var site = "https://store.mobilenativefoundation.org";
  var concepts = "/docs/concepts/store5/";
  var topics = {
    "store/store": concepts + "store",
    "mutable-store/building/overview": concepts + "mutable-store",
    "mutable-store/building/builder": concepts + "mutable-store",
    "mutable-store/building/implementations/bookkeeper": concepts + "bookkeeper",
    "mutable-store/building/implementations/converter": concepts + "converter",
    "mutable-store/building/implementations/fetcher": concepts + "fetcher",
    "mutable-store/building/implementations/source-of-truth": concepts + "source-of-truth",
    "mutable-store/building/implementations/updater": concepts + "updater",
    "mutable-store/building/implementations/validator": concepts + "validator",
  };
  var topic = location.pathname
    .replace(/^\/Store\//i, "")
    .replace(/^docs\//, "")
    .replace(/(?:\/index)?(?:\.html|\.md)?\/?$/, "");
  var fallback = topic.indexOf("mutable-store/") === 0 ? concepts + "mutable-store" : "/";
  location.replace(site + (Object.prototype.hasOwnProperty.call(topics, topic) ? topics[topic] : fallback));
})();
