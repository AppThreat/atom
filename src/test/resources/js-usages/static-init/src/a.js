const _ = require("lodash");

class Settings {
  static options = _.merge({}, { depth: 1 });
  static {
    _.debounce(() => 1);
  }
}

class Constants {
  static limit = 1;
  static {
    const names = ["a"];
  }
}

module.exports = { Settings, Constants };
