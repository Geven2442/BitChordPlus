import { CircleArrowDown } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { settingsUi } from '@/pages/settingsStyles';
import { checkForUpdates, openUpdateDialog, useSoftwareUpdate } from './softwareUpdate';

type Check = 'idle' | 'checking' | 'latest' | 'failed';

/**
 * Settings › Software Update: asks GitHub now instead of waiting for the
 * app's own check (after launch, then every few hours). A newer version opens
 * the update popup; once one is known the button leads straight to it.
 */
export function SoftwareUpdateRow() {
  const snapshot = useSoftwareUpdate();
  const [check, setCheck] = useState<Check>('idle');
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => void (mounted.current = false);
  }, []);

  const available = snapshot?.available ?? null;
  const run = async () => {
    setCheck('checking');
    const result = await checkForUpdates();
    if (mounted.current) setCheck(result === 'available' ? 'idle' : result);
  };

  const status =
    check === 'checking'
      ? 'Checking for updates…'
      : check === 'failed'
        ? 'Couldn’t check for updates. Check your connection and try again.'
        : available
          ? `Version ${available.version} is available`
          : check === 'latest'
            ? 'You’re on the latest version'
            : snapshot
              ? `Current version ${snapshot.currentVersion}`
              : null;

  return (
    <div className={settingsUi.integration}>
      <CircleArrowDown size={20} />
      <span className={settingsUi.rowText}>
        <span>Software Update</span>
        <span className={settingsUi.rowDetail} role="status">
          {status}
        </span>
      </span>
      {available && check !== 'checking' ? (
        <button type="button" className={settingsUi.primaryButton} onClick={openUpdateDialog}>
          Update
        </button>
      ) : (
        <button type="button" className={settingsUi.secondaryButton} disabled={check === 'checking'} onClick={() => void run()}>
          Check for updates
        </button>
      )}
    </div>
  );
}
