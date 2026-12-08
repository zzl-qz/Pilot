import { Icon } from './Icon.jsx';
import { IconActionButton } from './ui/IconActionButton.js';
import './dialog-header.css';

export function DialogCloseButton({ onClose, label = '关闭弹窗', disabled }: { onClose?: () => void; label?: string; disabled?: boolean }) {
  return <IconActionButton
    variant="ghost"
    size="sm"
    className="dialog-close"
    label={label}
    title={`${label}（Esc）`}
    icon={<Icon name="close" />}
    onClick={onClose}
    disabled={disabled}
  />;
}
