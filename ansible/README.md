# Ansible Configuration for Control Plane Nodes

This directory contains Ansible playbooks and roles for managing Kubernetes control plane nodes on Orange Pi Zero 3 devices.

## Test CI Integration

## Overview

The Ansible configuration manages:
- User creation and SSH access
- Network configuration (static IPs, disable WiFi/Bluetooth)
- Cloudflare CLI for SSH tunneling
- Kubernetes components (kubeadm, kubelet, cri-o)

## Target Nodes

- `shanghai-1` (192.168.10.102)
- `shanghai-2` (192.168.10.103)
- `shanghai-3` (192.168.10.104)

All nodes are Orange Pi Zero 3 devices running Armbian.

## Prerequisites

The control environment requires **Python 3.11 or later** and **Ansible 12.2.0 or later**.
CI uses Python 3.12; `.python-version` selects the default local Python version.
Python 3.10 is no longer supported on the control machine: it resolves to older
Ansible/ansible-core releases affected by GHSA-8ggh-xwr9-3373 and
GHSA-w8p5-mx5w-cpqj. Use the committed lock to select patched releases.
These requirements apply to the machine running Ansible, not the managed nodes;
target Python support depends on the selected ansible-core release.

1. Install uv (Python package manager):
   ```bash
   curl -LsSf https://astral.sh/uv/install.sh | sh
   ```

2. Install Python dependencies:
   ```bash
   cd ansible
   uv sync --locked
   source .venv/bin/activate
   ```

## Directory Structure

```
ansible/
├── inventories/
│   └── production/
│       └── hosts.yml      # Inventory with node definitions
├── playbooks/
│   └── control-plane.yml  # Main playbook
├── roles/
│   ├── user_management/   # User and SSH configuration
│   └── network_configuration/  # Network settings
├── group_vars/
│   └── control_plane.yml  # Group variables
└── requirements.yml       # Ansible collections（公式 GitHub の commit に固定。Galaxy は使わない）
```

## Usage

### Run the complete playbook

```bash
cd ansible
source .venv/bin/activate
ansible-playbook playbooks/control-plane.yml
```

### Run specific roles

```bash
# Only configure users
ansible-playbook playbooks/control-plane.yml --tags users

# Only configure network
ansible-playbook playbooks/control-plane.yml --tags network
```

### Test with Molecule

Each role includes Molecule tests for TDD with Orange Pi Zero 3 simulation:

```bash
cd ansible/roles/user_management
source ../../.venv/bin/activate
molecule test
```

**Note**: Tests simulate Orange Pi Zero 3 environment using Debian containers with ARM64-compatible settings and hardware simulation.

## Roles

### user_management
- Creates `boxp` user with sudo privileges
- **GitHub Integration**: Automatically fetches SSH keys from `github.com/{username}.keys`
- **Manual Option**: Supports manual SSH key configuration
- Sets up passwordless sudo

### network_configuration
- Configures static IP addresses
- Sets up DNS servers
- Disables WiFi and Bluetooth
- Creates systemd service to persist wireless settings

## Development

This project follows TDD practices:
1. Write Molecule tests first
2. Implement Ansible roles to pass tests
3. Run `ansible-lint` for code quality
4. All changes are tested in CI/CD

## CI/CD

GitHub Actions workflow runs on every PR:
- ansible-lint for code quality
- Molecule tests for all roles
- Validates playbook syntax

## Variables

Key variables to configure in `group_vars/control_plane.yml`:

### GitHub SSH Key Integration (Recommended)
```yaml
user_management_use_github_keys: true
user_management_github_username: "boxp"
```

### Manual SSH Key (Alternative)
```yaml
user_management_use_github_keys: false
user_management_ssh_key: "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQC... boxp@example.com"
```

### Other Variables
- `kubernetes_version`: Kubernetes version to install
- `crio_version`: CRI-O version to install

## Security Notes

- All nodes use SSH access via Cloudflare Tunnel
- WiFi and Bluetooth are disabled for security
- boxp user has passwordless sudo (configure carefully)