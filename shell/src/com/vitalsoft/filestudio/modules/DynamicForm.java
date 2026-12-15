package com.vitalsoft.filestudio.modules;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.vitalsoft.filestudio.runtime.UiSchema;
import com.vitalsoft.filestudio.services.CategoryRules;
import com.vitalsoft.filestudio.services.SettingsService;
import com.vitalsoft.filestudio.views.Pickers;
import com.vitalsoft.filestudio.views.Ui;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.RadioButton;
import javafx.scene.control.Separator;
import javafx.scene.control.Slider;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Renders a module's declared controls. Only the fixed control types can appear. */
public final class DynamicForm extends GridPane {
    private final UiSchema schema;
    private final SettingsService settings;
    private final Map<String, JsonElement> values = new HashMap<>();
    private final Map<String, Consumer<JsonElement>> setters = new HashMap<>();
    private final Map<UiSchema.Control, List<Node>> rows = new LinkedHashMap<>();

    public DynamicForm(UiSchema schema, SettingsService settings, JsonObject saved) {
        this.schema = schema;
        this.settings = settings;
        getStyleClass().add("form");
        int row = 0;
        for (UiSchema.Control c : schema.controls()) {
            List<Node> nodes = new ArrayList<>();
            if (c.type().equals("separator")) {
                Separator line = new Separator();
                add(line, 0, row, 2, 1);
                nodes.add(line);
            } else if (c.type().equals("label")) {
                Node text = Ui.label(c.label(), "muted");
                add(text, 0, row, 2, 1);
                nodes.add(text);
            } else {
                Node label = Ui.label(c.label(), "form-label");
                Node editor = editor(c);
                editor.setId("opt-" + c.id());
                editor.setAccessibleText(c.label());
                addRow(row, label, editor);
                nodes.add(label);
                nodes.add(editor);
            }
            rows.put(c, nodes);
            row++;
        }
        for (UiSchema.Control c : schema.controls()) {
            if (c.holdsValue()) {
                set(c, UiSchema.initialValue(c));
                if (c.defaultFrom() != null) {
                    set(c, new JsonPrimitive(settings.getBoolean(c.defaultFrom())));
                }
                if (saved.has(c.id())) {
                    try {
                        set(c, saved.get(c.id()));
                    } catch (RuntimeException e) {
                        set(c, UiSchema.initialValue(c)); // saved by an older, incompatible schema
                    }
                }
            }
        }
        updateVisibility();
    }

    /** @throws IllegalArgumentException with a message for the user */
    public JsonObject collect() {
        return schema.collect(values);
    }

    /** Everything entered, including hidden controls, for saving. */
    public JsonObject snapshot() {
        JsonObject o = new JsonObject();
        values.forEach(o::add);
        return o;
    }

    private void set(UiSchema.Control c, JsonElement value) {
        setters.get(c.id()).accept(value);
        values.put(c.id(), value);
    }

    private void changed(String id, JsonElement value) {
        values.put(id, value);
        updateVisibility();
    }

    private void updateVisibility() {
        Set<String> shown = schema.visible(values);
        rows.forEach((control, nodes) -> {
            boolean visible = control.holdsValue() ? shown.contains(control.id())
                    : schema.isVisible(control, values, shown);
            nodes.forEach(n -> {
                n.setVisible(visible);
                n.setManaged(visible);
            });
        });
    }

    private Node editor(UiSchema.Control c) {
        String id = c.id();
        switch (c.type()) {
            case "checkbox" -> {
                CheckBox box = new CheckBox();
                box.selectedProperty().addListener((o, a, b) -> changed(id, new JsonPrimitive(b)));
                setters.put(id, v -> box.setSelected(v.getAsBoolean()));
                return box;
            }
            case "toggle" -> {
                ToggleButton toggle = new ToggleButton("Off");
                toggle.selectedProperty().addListener((o, a, b) -> {
                    toggle.setText(b ? "On" : "Off");
                    changed(id, new JsonPrimitive(b));
                });
                setters.put(id, v -> toggle.setSelected(v.getAsBoolean()));
                return toggle;
            }
            case "dropdown" -> {
                ComboBox<UiSchema.Option> combo = new ComboBox<>();
                combo.getItems().addAll(c.options());
                combo.setConverter(new StringConverter<>() {
                    @Override
                    public String toString(UiSchema.Option o) {
                        return o == null ? "" : o.label();
                    }

                    @Override
                    public UiSchema.Option fromString(String text) {
                        return null;
                    }
                });
                combo.valueProperty().addListener((o, a, b) -> {
                    if (b != null) {
                        changed(id, new JsonPrimitive(b.value()));
                    }
                });
                setters.put(id, v -> combo.setValue(option(c, v.getAsString())));
                return combo;
            }
            case "radio" -> {
                ToggleGroup group = new ToggleGroup();
                VBox box = new VBox(4);
                for (UiSchema.Option option : c.options()) {
                    RadioButton button = new RadioButton(option.label());
                    button.setUserData(option.value());
                    button.setToggleGroup(group);
                    button.setMnemonicParsing(false);
                    box.getChildren().add(button);
                }
                group.selectedToggleProperty().addListener((o, a, b) -> {
                    if (b != null) {
                        changed(id, new JsonPrimitive((String) b.getUserData()));
                    }
                });
                setters.put(id, v -> {
                    option(c, v.getAsString());
                    group.getToggles().stream().filter(t -> t.getUserData().equals(v.getAsString()))
                            .forEach(group::selectToggle);
                });
                return box;
            }
            case "multiselect" -> {
                VBox box = new VBox(4);
                List<CheckBox> boxes = new ArrayList<>();
                for (UiSchema.Option option : c.options()) {
                    CheckBox check = new CheckBox(option.label());
                    check.setUserData(option.value());
                    check.setMnemonicParsing(false);
                    check.setOnAction(e -> changed(id, checked(boxes)));
                    boxes.add(check);
                    box.getChildren().add(check);
                }
                setters.put(id, v -> boxes.forEach(check -> check.setSelected(
                        v.getAsJsonArray().contains(new JsonPrimitive((String) check.getUserData())))));
                return box;
            }
            case "slider" -> {
                Slider slider = new Slider(c.min(), c.max(), c.min());
                slider.setPrefWidth(220);
                javafx.scene.control.Label shown = new javafx.scene.control.Label(String.valueOf((long) c.min()));
                slider.valueProperty().addListener((o, a, b) -> {
                    long whole = Math.round(b.doubleValue());
                    shown.setText(String.valueOf(whole));
                    changed(id, new JsonPrimitive(whole));
                });
                setters.put(id, v -> {
                    slider.setValue(v.getAsDouble());
                    shown.setText(String.valueOf(Math.round(v.getAsDouble())));
                });
                HBox box = new HBox(slider, shown);
                box.getStyleClass().add("row");
                return box;
            }
            case "number" -> {
                TextField field = new TextField();
                field.setPrefColumnCount(10);
                field.textProperty().addListener((o, a, b) -> changed(id, number(b)));
                setters.put(id, v -> {
                    double d = v.getAsDouble();
                    field.setText(d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d));
                });
                return field;
            }
            case "file-types" -> {
                TextField field = new TextField();
                field.setPrefColumnCount(28);
                field.setPromptText("jpg, png, pdf");
                field.textProperty().addListener((o, a, b) -> {
                    JsonArray list = new JsonArray();
                    CategoryRules.parseExtensions(b).forEach(list::add);
                    changed(id, list);
                });
                setters.put(id, v -> {
                    List<String> parts = new ArrayList<>();
                    v.getAsJsonArray().forEach(e -> parts.add(e.getAsString()));
                    field.setText(String.join(", ", parts));
                });
                return field;
            }
            case "directory" -> {
                TextField field = new TextField();
                field.setPrefColumnCount(28);
                field.textProperty().addListener((o, a, b) -> changed(id, new JsonPrimitive(b)));
                setters.put(id, v -> field.setText(v.getAsString()));
                Button choose = new Button("Choose…");
                choose.setOnAction(e -> Pickers.folder(choose.getScene().getWindow(), c.label(), field.getText(),
                        settings).ifPresent(field::setText));
                HBox box = new HBox(field, choose);
                box.getStyleClass().add("row");
                return box;
            }
            default -> {
                TextField field = new TextField();
                field.setPrefColumnCount(28);
                field.textProperty().addListener((o, a, b) -> changed(id, new JsonPrimitive(b)));
                setters.put(id, v -> field.setText(v.getAsString()));
                return field;
            }
        }
    }

    private static UiSchema.Option option(UiSchema.Control c, String value) {
        return c.options().stream().filter(o -> o.value().equals(value)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown choice " + value));
    }

    private static JsonArray checked(List<CheckBox> boxes) {
        JsonArray list = new JsonArray();
        boxes.stream().filter(CheckBox::isSelected).forEach(b -> list.add((String) b.getUserData()));
        return list;
    }

    /** Unparsable input is kept as text so validation can reject it. */
    private static JsonElement number(String text) {
        try {
            String t = text.trim();
            return t.matches("-?\\d+") ? new JsonPrimitive(Long.parseLong(t)) : new JsonPrimitive(Double.parseDouble(t));
        } catch (NumberFormatException e) {
            return new JsonPrimitive(text);
        }
    }
}
