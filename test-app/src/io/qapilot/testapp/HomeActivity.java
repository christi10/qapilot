package io.qapilot.testapp;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A greeting, a field that echoes what is typed, a confirmation dialog and a list of 40 rows to scroll. */
public class HomeActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.home);
        ((TextView) findViewById(R.id.welcome)).setText("Welcome, " + getIntent().getStringExtra("user"));
        TextView echo = findViewById(R.id.echo);
        ((EditText) findViewById(R.id.search)).addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { echo.setText(s.length() == 0 ? "" : "You typed: " + s); }
        });
        findViewById(R.id.delete).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Delete everything?")
                .setMessage("This cannot be undone.")
                .setPositiveButton("Delete", (d, w) -> echo.setText("Deleted"))
                .setNegativeButton("Cancel", null)
                .show());
        LinearLayout items = findViewById(R.id.items);
        for (int i = 1; i <= 40; i++) {
            TextView row = new TextView(this);
            row.setText("Row " + i);
            row.setTextSize(18);
            row.setPadding(0, 32, 0, 32);
            final int n = i;
            row.setOnClickListener(v -> echo.setText("Opened row " + n));
            items.addView(row);
        }
    }
}
