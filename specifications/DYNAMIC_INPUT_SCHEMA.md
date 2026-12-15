# Dynamic input schema v1

Data only. No FXML, scripts, class names, CSS or expressions.

```json
{"schema_version":1,"controls":[
 {"id":"case","type":"dropdown","label":"Case","default":"keep",
  "options":[{"value":"keep","label":"Keep"},{"value":"lower","label":"lower"}]},
 {"id":"custom","type":"checkbox","label":"Custom extensions","default":false},
 {"id":"exts","type":"text","label":"Extensions","maxLength":200,
  "visible_when":{"control":"custom","equals":true}}]}
```

Types: `dropdown`, `checkbox`, `toggle`, `text`, `number`, `radio`, `multiselect`, `slider`, `file-types`, `directory`, `label`, `separator`.

Other fields: `default`, `min`, `max` (number, slider), `maxLength` (text), `required` (text, directory), and `default_from`, which takes the default from a shell setting (`files.includeHidden` or `files.followSymlinks` only).

The last values are saved per module and discarded if `schema_version` changes.

Limits: 100 controls, 200 options per control, unique ids, text is never interpreted as markup. `visible_when` supports one `equals` test against an earlier control. Hidden values are not submitted. Unknown types or versions reject the schema. The shell validates, and the worker validates again.
