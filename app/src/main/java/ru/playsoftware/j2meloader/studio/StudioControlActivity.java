package ru.playsoftware.j2meloader.studio;

import android.os.Bundle;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

public class StudioControlActivity extends AppCompatActivity {
	@Override
	protected void onCreate(@Nullable Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		StudioControlDialog.show(this, null, () -> {
			if (!isFinishing()) {
				finish();
			}
		});
	}
}
