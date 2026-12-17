package io.qapilot.testapp;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

/** Log in with any username and the password 1234. */
public class LoginActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.login);
        EditText user = findViewById(R.id.username);
        EditText pass = findViewById(R.id.password);
        TextView error = findViewById(R.id.error);
        findViewById(R.id.login).setOnClickListener(v -> {
            if (user.getText().toString().trim().isEmpty() || !pass.getText().toString().equals("1234")) {
                error.setText(user.getText().toString().trim().isEmpty() ? "Enter your username" : "Wrong password");
                error.setVisibility(View.VISIBLE);
                return;
            }
            error.setVisibility(View.GONE);
            startActivity(new Intent(this, HomeActivity.class).putExtra("user", user.getText().toString().trim()));
        });
    }
}
