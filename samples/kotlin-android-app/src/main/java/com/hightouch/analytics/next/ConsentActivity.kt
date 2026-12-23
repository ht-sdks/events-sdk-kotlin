package com.hightouch.analytics.next

import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentTransaction
import com.hightouch.analytics.kotlin.core.EventType
import com.hightouch.analytics.next.plugins.ConsentTracking

/**
 * Same as MainActivity but presents the user with a dialog to ask for tracking consent.
 * If not given consent,future events through analytics will be dropped.
 */
class ConsentActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val analytics = MainApplication.analytics ?: return showSetupInstructions()
        setContentView(R.layout.activity_sample)

        val trackFragment = EventFragment(EventType.Track, analytics)
        val identifyFragment = EventFragment(EventType.Identify, analytics)
        val screenFragment = EventFragment(EventType.Screen, analytics)
        val groupFragment = EventFragment(EventType.Group, analytics)

        // Add consent tracking plugin
        analytics.add(ConsentTracking)

        // Show consent tracking dialog
        ConsentTracking.getConsentDialog(this).show()

        findViewById<Button>(R.id.trackBtn).setOnClickListener {
            loadFragment(trackFragment)
        }
        findViewById<Button>(R.id.identifyBtn).setOnClickListener {
            loadFragment(identifyFragment)
        }
        findViewById<Button>(R.id.screenBtn).setOnClickListener {
            loadFragment(screenFragment)
        }
        findViewById<Button>(R.id.groupBtn).setOnClickListener {
            loadFragment(groupFragment)
        }
    }

    private fun loadFragment(fragment: Fragment) {
        // create a FragmentManager
        val fm: FragmentManager = this.supportFragmentManager
        // create a FragmentTransaction to begin the transaction and replace the Fragment
        val fragmentTransaction: FragmentTransaction = fm.beginTransaction()
        // replace the FrameLayout with new Fragment
        fragmentTransaction.replace(R.id.frameLayout, fragment)
        fragmentTransaction.commit() // save the changes
    }
}