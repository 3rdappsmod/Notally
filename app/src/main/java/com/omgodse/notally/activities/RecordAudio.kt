package com.omgodse.notally.activities

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.omgodse.notally.R
import com.omgodse.notally.audio.AudioRecordService
import com.omgodse.notally.audio.LocalBinder
import com.omgodse.notally.audio.Status
import com.omgodse.notally.databinding.ActivityRecordAudioBinding
import com.omgodse.notally.miscellaneous.IO

class RecordAudio : AppCompatActivity() {

    private var service: AudioRecordService? = null
    private lateinit var connection: ServiceConnection

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityRecordAudioBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backCallback)

        val intent = Intent(this, AudioRecordService::class.java)
        startService(intent)

        connection = object : ServiceConnection {

            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = (binder as LocalBinder<AudioRecordService>).getService()
                updateUI(binding, requireNotNull(service))
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
                backCallback.isEnabled = false
            }
        }

        bindService(intent, connection, BIND_AUTO_CREATE)

        binding.Main.setOnClickListener {
            val service = this.service
            if (service != null) {
                when (service.status) {
                    Status.PAUSED -> service.resume()
                    Status.READY -> service.start()
                    Status.RECORDING -> service.pause()
                }
                updateUI(binding, service)
            }
        }

        binding.Stop.setOnClickListener {
            val service = this.service
            if (service != null) {
                stopRecording(service)
            }
        }

        binding.Toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (service != null) {
            unbindService(connection)
            service = null
        }
        if (isFinishing) {
            val intent = Intent(this, AudioRecordService::class.java)
            stopService(intent)
        }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val service = this@RecordAudio.service
            if (service != null && service.status != Status.READY) {
                MaterialAlertDialogBuilder(this@RecordAudio)
                    .setMessage(R.string.save_recording)
                    .setPositiveButton(R.string.save) { _, _ -> stopRecording(service) }
                    .setNegativeButton(R.string.discard) { _, _ -> discard(service) }
                    .show()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }


    private fun discard(service: AudioRecordService) {
        service.stop()
        IO.getTempAudioFile(this).delete()
        finish()
    }

    private fun stopRecording(service: AudioRecordService) {
        if (service.stop()) {
            setResult(RESULT_OK)
        } else Toast.makeText(this, R.string.something_went_wrong, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun updateUI(binding: ActivityRecordAudioBinding, service: AudioRecordService) {
        backCallback.isEnabled = service.status != Status.READY
        binding.Timer.base = service.getBase()
        when (service.status) {
            Status.READY -> {
                binding.Stop.isEnabled = false
                binding.Main.setText(R.string.start)
            }
            Status.RECORDING -> {
                binding.Timer.start()
                binding.Stop.isEnabled = true
                binding.Main.setText(R.string.pause)
            }
            Status.PAUSED -> {
                binding.Timer.stop()
                binding.Stop.isEnabled = true
                binding.Main.setText(R.string.resume)
            }
        }
    }
}